package cn.zhangheng.record.record;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * FLV 分段写入器：边收流边解析 FLV 标签，达到大小阈值后在「关键帧标签之前」切段。
 * <p>
 * 为什么不能直接按字节切：
 * <ul>
 *     <li>FLV 由 13 字节文件头 + 若干 tag 组成，从 tag 中间切开后一段文件无法解析；</li>
 *     <li>新分段必须带 FLV 头、AVC/AAC 序列头（SPS/PPS、AudioSpecificConfig），否则播放器/ffmpeg 无法解码；</li>
 *     <li>从关键帧开始才能保证新分段首帧可独立解码。</li>
 * </ul>
 * 因此这里缓存最近一次的 AVC/AAC 序列头，切段时依次写入：FLV 头 → 视频序列头 → 音频序列头 → 当前关键帧标签。
 * 标签数据跨 read 缓冲区时用状态机衔接，不会丢字节；非 FLV 流（前 3 字节不是 FLV）退化为按大小直接切。
 *
 * @author: ZhangHeng
 */
final class FlvSegmentWriter implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(FlvSegmentWriter.class);

    /** FLV 文件头 + PreviousTagSize0 */
    private static final int FLV_HEADER_LEN = 13;
    /** Tag Header：类型 1 + 数据长度 3 + 时间戳 3 + 时间戳扩展 1 + StreamID 3 */
    private static final int TAG_HEADER_LEN = 11;
    /** 解析关键帧/序列头只需要 tag 数据的前几个字节 */
    private static final int TAG_PREFIX_MAX = 5;
    /** 序列头一般只有几十字节，超过这个大小就不缓存，避免异常流占内存 */
    private static final int MAX_SEQUENCE_HEADER_BYTES = 1024 * 1024;
    /** 到达阈值后等关键帧的最长时间；超时就在下一个 tag 边界强切，避免单文件无限增长 */
    private static final long KEYFRAME_WAIT_MS = 30_000L;

    private enum State {
        FLV_HEADER, TAG_HEADER, TAG_PREFIX, TAG_BODY, RAW
    }

    interface SegmentListener {
        /** 一个分段已经写完并关闭（不含最后一段，最后一段由 Recorder.onComplete 上报） */
        void onSegment(String path, long bytes, long durationMs);
    }

    private final Path basePath;
    private final String baseName;
    private final String extension;
    private final long segmentLimitBytes;
    private final SegmentListener listener;

    private FileOutputStream fos;
    private BufferedOutputStream out;
    private Path currentPath;
    private int segmentIndex;
    private long segmentBytes;
    private long totalBytes;
    private long segmentStartMs;
    private long lastSegmentDurationMs;
    private boolean closed;

    private State state = State.FLV_HEADER;

    private final byte[] flvHeader = new byte[FLV_HEADER_LEN];
    private int flvHeaderGot;
    private boolean flvHeaderValid;

    private final byte[] tagHeader = new byte[TAG_HEADER_LEN];
    private int tagHeaderGot;
    private final byte[] tagPrefix = new byte[TAG_PREFIX_MAX];
    private int tagPrefixNeed;
    private int tagPrefixGot;
    private int tagType;
    private int tagDataSize;
    private long tagBodyRemaining;
    private boolean tagIsKeyframe;
    private boolean tagIsVideoSeq;
    private boolean tagIsAudioSeq;

    private ByteArrayOutputStream capture;
    private boolean captureIsVideo;
    private byte[] videoSeqHeader;
    private byte[] audioSeqHeader;

    private boolean rotatePending;
    private long rotateDeadlineMs;

    FlvSegmentWriter(Path basePath, long segmentLimitBytes, SegmentListener listener) throws IOException {
        this.basePath = basePath;
        this.segmentLimitBytes = Math.max(1L, segmentLimitBytes);
        this.listener = listener;
        String fileName = basePath.getFileName() == null ? "record.flv" : basePath.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        this.baseName = dot > 0 ? fileName.substring(0, dot) : fileName;
        this.extension = dot > 0 ? fileName.substring(dot) : "";
        openSegment();
    }

    /* ======================== 对外写入 ======================== */

    void write(byte[] data, int off, int len) throws IOException {
        if (closed || len <= 0) {
            return;
        }
        int pos = off;
        int end = off + len;
        while (pos < end) {
            switch (state) {
                case FLV_HEADER: {
                    int n = Math.min(FLV_HEADER_LEN - flvHeaderGot, end - pos);
                    System.arraycopy(data, pos, flvHeader, flvHeaderGot, n);
                    pos += n;
                    flvHeaderGot += n;
                    if (flvHeaderGot == FLV_HEADER_LEN) {
                        flvHeaderValid = flvHeader[0] == 'F' && flvHeader[1] == 'L' && flvHeader[2] == 'V';
                        emit(flvHeader, 0, FLV_HEADER_LEN);
                        if (flvHeaderValid) {
                            state = State.TAG_HEADER;
                        } else {
                            log.warn("录制流不是标准 FLV（前3字节={}），退化为按大小直接分段",
                                    new String(flvHeader, 0, 3, StandardCharsets.ISO_8859_1));
                            state = State.RAW;
                        }
                    }
                    break;
                }
                case RAW: {
                    emit(data, pos, end - pos);
                    pos = end;
                    if (segmentBytes >= segmentLimitBytes) {
                        rotate();
                    }
                    break;
                }
                case TAG_HEADER: {
                    int n = Math.min(TAG_HEADER_LEN - tagHeaderGot, end - pos);
                    System.arraycopy(data, pos, tagHeader, tagHeaderGot, n);
                    pos += n;
                    tagHeaderGot += n;
                    if (tagHeaderGot == TAG_HEADER_LEN) {
                        parseTagHeader();
                        tagPrefixGot = 0;
                        state = State.TAG_PREFIX;
                    }
                    break;
                }
                case TAG_PREFIX: {
                    int n = Math.min(tagPrefixNeed - tagPrefixGot, end - pos);
                    if (n > 0) {
                        System.arraycopy(data, pos, tagPrefix, tagPrefixGot, n);
                        pos += n;
                        tagPrefixGot += n;
                    }
                    if (tagPrefixGot >= tagPrefixNeed) {
                        analyzeTag();
                        if (shouldRotateBeforeTag()) {
                            rotate();
                        }
                        beginTag();
                        state = State.TAG_BODY;
                    }
                    break;
                }
                case TAG_BODY: {
                    int n = (int) Math.min(tagBodyRemaining, end - pos);
                    emit(data, pos, n);
                    pos += n;
                    tagBodyRemaining -= n;
                    if (tagBodyRemaining == 0) {
                        endTag();
                        state = State.TAG_HEADER;
                        markRotateIfNeeded();
                    }
                    break;
                }
                default:
                    throw new IllegalStateException("未知状态：" + state);
            }
        }
    }

    /** 定期落盘：调用方每 5 秒左右调一次，避免异常退出丢最近的数据 */
    void sync() throws IOException {
        if (out != null) {
            out.flush();
        }
        if (fos != null) {
            fos.getFD().sync();
        }
    }

    /** 录制结束：把状态机里尚未写出的半个 tag 头/前缀补写进文件，然后关闭 */
    void finish() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        lastSegmentDurationMs = Math.max(0L, System.currentTimeMillis() - segmentStartMs);
        try {
            flushPending();
        } finally {
            closeStreams();
        }
    }

    @Override
    public void close() throws IOException {
        finish();
    }

    /* ======================== getter ======================== */

    String getCurrentPath() {
        return currentPath == null ? basePath.toString() : currentPath.toString();
    }

    long getCurrentSegmentBytes() {
        return segmentBytes;
    }

    long getTotalBytes() {
        return totalBytes;
    }

    int getSegmentIndex() {
        return segmentIndex;
    }

    long getCurrentSegmentDurationMs() {
        if (fos == null) {
            return Math.max(0L, lastSegmentDurationMs);
        }
        return Math.max(0L, System.currentTimeMillis() - segmentStartMs);
    }

    /* ======================== 标签解析 ======================== */

    private void parseTagHeader() {
        tagType = tagHeader[0] & 0xFF;
        tagDataSize = ((tagHeader[1] & 0xFF) << 16) | ((tagHeader[2] & 0xFF) << 8) | (tagHeader[3] & 0xFF);
        tagPrefixNeed = Math.min(TAG_PREFIX_MAX, tagDataSize);
    }

    private void analyzeTag() {
        tagIsKeyframe = false;
        tagIsVideoSeq = false;
        tagIsAudioSeq = false;
        if (tagType == 9 && tagPrefixGot >= 1) {
            int first = tagPrefix[0] & 0xFF;
            // FrameType 高 4 位：1 = keyframe；CodecID 低 4 位：7 = AVC
            tagIsKeyframe = ((first >> 4) & 0x0F) == 1;
            if ((first & 0x0F) == 7 && tagPrefixGot >= 2) {
                // AVCPacketType：0 = AVC sequence header（SPS/PPS）
                tagIsVideoSeq = tagPrefix[1] == 0;
            }
        } else if (tagType == 8 && tagPrefixGot >= 2) {
            int first = tagPrefix[0] & 0xFF;
            // SoundFormat 高 4 位：10 = AAC；AACPacketType：0 = AudioSpecificConfig
            tagIsAudioSeq = ((first >> 4) & 0x0F) == 10 && tagPrefix[1] == 0;
        }
    }

    private void beginTag() throws IOException {
        capture = null;
        captureIsVideo = false;
        if ((tagIsVideoSeq || tagIsAudioSeq) && tagDataSize <= MAX_SEQUENCE_HEADER_BYTES) {
            capture = new ByteArrayOutputStream(Math.min(tagDataSize + TAG_HEADER_LEN + 4, 4096));
            captureIsVideo = tagIsVideoSeq;
        }
        // tag header 和前缀解析完才决定是否切段，这里统一写进（可能是新的）文件
        emit(tagHeader, 0, TAG_HEADER_LEN);
        if (tagPrefixGot > 0) {
            emit(tagPrefix, 0, tagPrefixGot);
        }
        // tag 数据剩余部分 + 4 字节 PreviousTagSize
        tagBodyRemaining = (long) tagDataSize - tagPrefixGot + 4;
        tagHeaderGot = 0;
    }

    private void endTag() {
        if (capture != null) {
            byte[] bytes = capture.toByteArray();
            if (captureIsVideo) {
                videoSeqHeader = bytes;
            } else {
                audioSeqHeader = bytes;
            }
            capture = null;
        }
    }

    private boolean shouldRotateBeforeTag() {
        if (!rotatePending) {
            return false;
        }
        // 关键帧或新的 AVC 序列头都是理想的分段起点；等太久没关键帧就强切
        return tagIsKeyframe || tagIsVideoSeq || System.currentTimeMillis() >= rotateDeadlineMs;
    }

    private void markRotateIfNeeded() {
        if (!rotatePending && segmentBytes >= segmentLimitBytes) {
            rotatePending = true;
            rotateDeadlineMs = System.currentTimeMillis() + KEYFRAME_WAIT_MS;
        }
    }

    /* ======================== 文件分段 ======================== */

    private void openSegment() throws IOException {
        int index = segmentIndex;
        Path path;
        do {
            index++;
            path = index == 1 ? basePath : basePath.resolveSibling(baseName + "-part" + index + extension);
        } while (index > 1 && Files.exists(path));
        segmentIndex = index;

        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        fos = new FileOutputStream(path.toFile());
        out = new BufferedOutputStream(fos, 256 * 1024);
        currentPath = path;
        segmentBytes = 0;
        segmentStartMs = System.currentTimeMillis();

        // 除了第一段（流里自带文件头），后续分段都补 FLV 头 + 最近一次的音视频序列头
        capture = null;
        if (flvHeaderValid) {
            emit(flvHeader, 0, FLV_HEADER_LEN);
            if (videoSeqHeader != null) {
                emit(videoSeqHeader, 0, videoSeqHeader.length);
            }
            if (audioSeqHeader != null) {
                emit(audioSeqHeader, 0, audioSeqHeader.length);
            }
        }
    }

    private void rotate() throws IOException {
        String closedPath = getCurrentPath();
        long closedBytes = segmentBytes;
        long closedDuration = Math.max(0L, System.currentTimeMillis() - segmentStartMs);
        lastSegmentDurationMs = closedDuration;
        closeStreams();
        openSegment();
        rotatePending = false;
        if (listener != null) {
            try {
                listener.onSegment(closedPath, closedBytes, closedDuration);
            } catch (Exception e) {
                // 回调（转码/入库）失败不能影响继续录制
                log.warn("分段回调处理失败：{}", e.getMessage(), e);
            }
        }
    }

    private void flushPending() throws IOException {
        switch (state) {
            case FLV_HEADER:
                if (flvHeaderGot > 0) {
                    emit(flvHeader, 0, flvHeaderGot);
                }
                break;
            case TAG_HEADER:
                if (tagHeaderGot > 0) {
                    emit(tagHeader, 0, tagHeaderGot);
                }
                break;
            case TAG_PREFIX:
                emit(tagHeader, 0, TAG_HEADER_LEN);
                if (tagPrefixGot > 0) {
                    emit(tagPrefix, 0, tagPrefixGot);
                }
                break;
            default:
                // TAG_BODY 的 header/prefix 已写过，剩余不完整数据无需补
                break;
        }
    }

    private void closeStreams() throws IOException {
        IOException error = null;
        if (out != null) {
            try {
                out.flush();
                if (fos != null) {
                    fos.getFD().sync();
                }
            } catch (IOException e) {
                error = e;
            }
        }
        try {
            if (out != null) {
                out.close();
            }
        } catch (IOException e) {
            if (error == null) error = e;
        }
        out = null;
        fos = null;
        if (error != null) {
            throw error;
        }
    }

    private void emit(byte[] data, int off, int len) throws IOException {
        if (out == null) {
            throw new IOException("分段文件已关闭");
        }
        out.write(data, off, len);
        segmentBytes += len;
        totalBytes += len;
        if (capture != null) {
            capture.write(data, off, len);
        }
    }
}
