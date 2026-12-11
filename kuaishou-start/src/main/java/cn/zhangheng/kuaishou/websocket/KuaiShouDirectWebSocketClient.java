package cn.zhangheng.kuaishou.websocket;

import lombok.extern.slf4j.Slf4j;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.api.KuaishouApis;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.msg.base.IKuaishouMsg;
import tech.ordinaryroad.live.chat.client.codec.kuaishou.protobuf.PayloadTypeOuterClass;
import tech.ordinaryroad.live.chat.client.kuaishou.config.KuaishouLiveChatClientConfig;
import tech.ordinaryroad.live.chat.client.kuaishou.listener.IKuaishouMsgListener;
import tech.ordinaryroad.live.chat.client.kuaishou.netty.handler.KuaishouBinaryFrameHandler;
import tech.ordinaryroad.live.chat.client.kuaishou.netty.handler.KuaishouCodecHandler;
import tech.ordinaryroad.live.chat.client.kuaishou.netty.handler.KuaishouConnectionHandler;
import tech.ordinaryroad.live.chat.client.servers.netty.client.base.BaseNettyClient;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;

import java.util.List;

/**
 * 使用 Playwright 页面拿到的 websocketInfo 直接建立快手 WebSocket。
 *
 * <p>官方库的 {@code KuaishouLiveChatClient} 构造时会自己请求 websocketinfo，
 * 游客请求会被反爬拦截（result=400002）。这里改成把 Playwright 页面已经拿到的
 * token/websocketUrls 注入进去，跳过库自带的 roomInit。</p>
 */
@Slf4j
public class KuaiShouDirectWebSocketClient extends BaseNettyClient<
        KuaishouLiveChatClientConfig,
        PayloadTypeOuterClass.PayloadType,
        IKuaishouMsg,
        IKuaishouMsgListener,
        KuaishouConnectionHandler,
        KuaishouBinaryFrameHandler> {

    private final KuaishouApis.RoomInitResult roomInitResult;
    private final String cookie;
    /** 自己持有的 EventLoopGroup：init 失败或 destroy 时都要显式释放，避免每次重连漏一条 Netty 线程 */
    private final NioEventLoopGroup eventLoopGroup;

    public KuaiShouDirectWebSocketClient(KuaishouLiveChatClientConfig config,
                                        KuaishouApis.RoomInitResult roomInitResult,
                                        String cookie,
                                        IKuaishouMsgListener listener) {
        this(config, roomInitResult, cookie, listener, new NioEventLoopGroup(1));
    }

    private KuaiShouDirectWebSocketClient(KuaishouLiveChatClientConfig config,
                                         KuaishouApis.RoomInitResult roomInitResult,
                                         String cookie,
                                         IKuaishouMsgListener listener,
                                         NioEventLoopGroup eventLoopGroup) {
        super(config, eventLoopGroup, null);
        this.eventLoopGroup = eventLoopGroup;
        this.roomInitResult = roomInitResult;
        this.cookie = cookie;
        addMsgListener(listener);
        try {
            init();
        } catch (RuntimeException e) {
            eventLoopGroup.shutdownGracefully();
            throw e;
        }
    }

    @Override
    public void destroy() {
        try {
            super.destroy();
        } finally {
            eventLoopGroup.shutdownGracefully();
        }
    }

    @Override
    public KuaishouConnectionHandler initConnectionHandler(
            tech.ordinaryroad.live.chat.client.commons.base.listener.IBaseConnectionListener<KuaishouConnectionHandler> clientConnectionListener) {
        return new KuaishouConnectionHandler(
                () -> new WebSocketClientProtocolHandler(
                        WebSocketClientProtocolConfig.newBuilder()
                                .webSocketUri(getConfig().getWebsocketUri())
                                .version(WebSocketVersion.V13)
                                .subprotocol(null)
                                .allowExtensions(true)
                                .customHeaders(new DefaultHttpHeaders())
                                .maxFramePayloadLength(getConfig().getMaxFramePayloadLength())
                                .handshakeTimeoutMillis(getConfig().getHandshakeTimeoutMillis())
                                .build()
                ),
                Long.valueOf(String.valueOf(getConfig().getRoomId())),
                roomInitResult,
                clientConnectionListener,
                cookie
        );
    }

    @Override
    protected void initChannel(SocketChannel channel) {
        channel.pipeline().addLast(new KuaishouCodecHandler());
        channel.pipeline().addLast(new KuaishouBinaryFrameHandler(
                getMsgListeners(),
                Long.valueOf(String.valueOf(getConfig().getRoomId()))
        ));
    }
}
