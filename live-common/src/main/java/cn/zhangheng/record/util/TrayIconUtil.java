package cn.zhangheng.record.util;

import cn.hutool.core.io.resource.ClassPathResource;
import cn.zhangheng.record.bean.Constant;
import com.zhangheng.bean.Debouncer;
import com.zhangheng.util.ThrowableUtil;
import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.AbstractBorder;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.RoundRectangle2D;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;


/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/26 星期一 04:54
 * @version: 1.0
 * @description:
 */
public class TrayIconUtil {
    private static final Logger log = LoggerFactory.getLogger(TrayIconUtil.class);
    /** 托盘菜单统一宽度，避免每项文字长度不同导致右侧参差不齐 */
    private static final int MENU_WIDTH = 224;
    private static final int MENU_ITEM_HEIGHT = 38;
    private static final Color MENU_BG = Color.WHITE;
    private static final Color MENU_TEXT = new Color(31, 41, 55);
    private static final Color MENU_MUTED = new Color(100, 116, 139);
    private static final Color MENU_HOVER = new Color(243, 247, 252);
    private static final Color MENU_DANGER = new Color(185, 28, 28);
    private static final Color MENU_DANGER_HOVER = new Color(255, 241, 240);
    private static final Color MENU_ACCENT = new Color(37, 99, 235);
    private static final Font MENU_FONT = new Font("Microsoft YaHei UI", Font.PLAIN, 14);
    private static final Font MENU_FONT_BOLD = new Font("Microsoft YaHei UI", Font.BOLD, 14);
    private Timer menuCloseTimer;

    @Getter
    private TrayIcon trayIcon;
    @Getter
    private JPopupMenu pop;//创建弹出式菜单
    @Getter
    private JMenuItem startRecordMenu, stopRecordMenu, closeMenu, openRoomMenu, playFlvVideo, openMonitorMenu, douyinVideoParseVideoMenu;
    private JPanel headerPanel;
    private JLabel headerPlatform;
    private JLabel headerName;
    private JLabel headerBadge;
    private volatile boolean livingStarted;
    private volatile boolean recording;
    @Setter
    @Getter
    private ClickListener clickListener;
    private final Debouncer debouncer = new Debouncer(250);
    private final String title;
    private static final SystemTray systemTray;
    private final String threadKey;
    private static final int MAX_ICON_LIMIT = Constant.maxMonitorThreads; // 系统托盘最大图标数量（根据系统调整）
    // 全局注册表：key=线程唯一标识，value=托盘图标实例（线程安全）
    private static final Map<String, TrayIconUtil> iconRegistry = new ConcurrentHashMap<>();
    @Getter
    private static final ThreadLocal<TrayIconUtil> threadInstance = new InheritableThreadLocal<>();

    // 静态初始化系统托盘
    static {
        if (SystemTray.isSupported()) {
            systemTray = SystemTray.getSystemTray();
            log.info("系统支持托盘功能，最大图标限制: {}", MAX_ICON_LIMIT);
        } else {
            systemTray = null;
            log.warn("操作系统不支持系统托盘功能，所有托盘图标操作将被忽略");
        }
    }


    private TrayIconUtil(String title) {
        this.threadKey = Thread.currentThread().getName();
        this.title = title;
    }

    private TrayIconUtil(String threadKey, String title) {
        this.threadKey = threadKey;
        this.title = title;
    }


    public static TrayIconUtil getInstance(String title) {
        return getInstance(Thread.currentThread().getName(), title);
    }

    /**
     * 查询已存在的托盘图标（不创建），用于判断某个常驻入口是否还在
     *
     * @param threadKey 实例唯一标识
     * @return 已存在的实例，没有则返回 null
     */
    public static TrayIconUtil getPresent(String threadKey) {
        return iconRegistry.get(threadKey);
    }

    /**
     * 获取线程对应的托盘图标实例（核心方法：防止重复创建）
     *
     * @param threadKey 线程唯一标识（必须全局唯一）
     * @param title     图标标题
     * @return 托盘图标实例（已存在则返回现有实例，否则创建新实例）
     */
    public static TrayIconUtil getInstance(String threadKey, String title) {
        // 1. 检查注册表，若已存在则直接返回
        if (iconRegistry.containsKey(threadKey)) {
            TrayIconUtil existingIcon = iconRegistry.get(threadKey);
            log.debug("线程[{}]：托盘图标已存在，返回现有实例", threadKey);
            return existingIcon;
        }

        // 2. 若不存在，创建新实例并注册（双重检查锁确保线程安全）
        // 检查是否超过最大限制
        if (iconRegistry.size() >= MAX_ICON_LIMIT) {
            log.error("线程[{}]：托盘图标已达上限({})，无法创建", threadKey, MAX_ICON_LIMIT);
            return null;
        }
        // 创建新实例并加入注册表
        TrayIconUtil newIcon = new TrayIconUtil(threadKey, title);
        iconRegistry.put(threadKey, newIcon);
        // 初始化图标（在EDT线程中执行）
        newIcon.initTrayIconInEDT();
//        log.info("线程[{}]：创建新托盘图标，当前总数: {}", threadKey, iconRegistry.size());

        return iconRegistry.get(threadKey);

    }

    private void initTrayIconInEDT() {
        if (systemTray != null) {
            // 检查是否超过最大图标限制
            if (iconRegistry.size() >= MAX_ICON_LIMIT) {
                log.error("线程[{}]：系统托盘图标已达上限({})，无法创建新图标", threadKey, MAX_ICON_LIMIT);
                return;
            }
            // 判断当前线程是否为EDT，避免在EDT中调用invokeAndWait导致死锁
            if (SwingUtilities.isEventDispatchThread()) {
                // 如果当前已是EDT，直接执行任务（无需通过invokeAndWait）
                executeTrayIconTask();
            } else {
                try {
                    // 同步提交任务到EDT，并等待任务完成
                    SwingUtilities.invokeAndWait(this::executeTrayIconTask);
                } catch (InterruptedException e) {
                    // 处理线程中断（恢复中断状态，避免中断丢失）
                    Thread.currentThread().interrupt();
                    log.error("等待EDT任务时被中断", e);
                } catch (InvocationTargetException e) {
                    // 处理任务执行中抛出的异常（异常被包装在InvocationTargetException中）
                    log.error("EDT中执行托盘任务失败", e.getTargetException());
                }
            }
        } else {
            log.warn("操作系统不支持系统托盘功能");
        }
    }

    // 将原lambda中的逻辑提取为独立方法，便于调用
    private synchronized void executeTrayIconTask() {
        ClassPathResource classPathResource = new ClassPathResource("/logo.png");
        try (InputStream inputStreamImg = classPathResource.getStream()) {
            Image iconImg = ImageIO.read(inputStreamImg);
            this.pop = new TrayPopupMenu();// 创建弹出式菜单
            pop.setLayout(new BoxLayout(pop, BoxLayout.Y_AXIS));
            pop.setBackground(MENU_BG);
            pop.setOpaque(true);
            pop.setBorder(BorderFactory.createCompoundBorder(
                    new RoundedLineBorder(new Color(214, 222, 235), 12),
                    new EmptyBorder(7, 7, 7, 7)));
            addActionListener(pop);
            trayIcon = new TrayIcon(iconImg, title, null);
            // 右键托盘图标弹出Swing菜单
            trayIcon.addMouseListener(new MouseAdapter() {
                // 右键弹出
                @Override
                public void mouseReleased(MouseEvent e) {
                    if (e.isPopupTrigger()) {
                        Point point = e.getLocationOnScreen();
                        showMenu(point);
                    } else {
                        pop.setVisible(false);
                    }
                }

                private void showMenu(Point point) {
                    int mx = point.x;
                    int my = point.y;
                    SwingUtilities.invokeLater(() -> {
                        // 先关闭旧的
                        pop.setVisible(false);
                        // 菜单放在鼠标左上方，并做屏幕边界收敛，避免贴边时被截断
                        Dimension size = pop.getPreferredSize();
                        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
                        int x = Math.max(screen.x + 8, Math.min(mx - size.width + 16, screen.x + screen.width - size.width - 8));
                        int y = Math.max(screen.y + 8, Math.min(my - size.height - 4, screen.y + screen.height - size.height - 8));
                        pop.show(null, x, y);

                        // 让菜单获得焦点 → 移开自动消失
                        pop.requestFocus();
                        if (menuCloseTimer != null) {
                            menuCloseTimer.stop();
                        }
                        menuCloseTimer = new Timer(200, event -> {
                            if (pop.isVisible()) {
                                Point mouse = MouseInfo.getPointerInfo().getLocation();
                                Rectangle bounds = pop.getBounds();
                                bounds.setLocation(pop.getLocationOnScreen());
                                bounds.grow(10, 10);
                                // 托盘图标在任务栏上，菜单通常弹在图标上方；
                                // 鼠标还停在图标上时不能立刻关闭，否则菜单会闪一下。
                                Rectangle iconArea = new Rectangle(point.x - 26, point.y - 26, 52, 52);
                                if (bounds.contains(mouse) || iconArea.contains(mouse)) {
                                    return;
                                }
                            }
                            //关闭显示
                            pop.setVisible(false);
                            ((Timer) event.getSource()).stop();
                        });
                        menuCloseTimer.setRepeats(true);
                        menuCloseTimer.start();
                    });
                }
            });

            trayIcon.setImageAutoSize(true);
            trayIcon.setToolTip(title);
            trayIcon.addActionListener(e -> {
                if (clickListener != null) {
                    log.debug("点击事件: 任务栏图标");
                    clickListener.iconClick(e);
                }
            });
            // 4. 添加到系统托盘（同步操作避免并发冲突）
            synchronized (systemTray) {
                systemTray.add(trayIcon);
                log.debug("线程[{}]：托盘图标创建成功，当前图标总数: {}", threadKey, iconRegistry.size());
            }
        } catch (IOException | AWTException e) {
            log.error("系统状态栏通知创建失败：" + ThrowableUtil.getAllCauseMessage(e), e);
        }
    }

    public void notifyMessage(String msg, TrayIcon.MessageType messageType) {
        if (trayIcon != null)
            trayIcon.displayMessage(title, msg, messageType);
    }

    public void notifyMessage(String msg) {
        notifyMessage(msg, TrayIcon.MessageType.INFO);
    }

    private void setTrayIconImage(String path) {
        if (trayIcon != null) {
            ClassPathResource classPathResource = new ClassPathResource(path);
            try (InputStream inputStreamImg = classPathResource.getStream()) {
                Image iconImg = ImageIO.read(inputStreamImg);
                trayIcon.setImage(iconImg);
            } catch (IOException e) {
                log.error("系统状态栏图标设置失败：" + ThrowableUtil.getAllCauseMessage(e));
            }
        }
    }

    public void setToolTip(String title) {
        if (trayIcon != null)
            trayIcon.setToolTip(title);
    }

    public void shutdown() {
        // 快速检查：若不在注册表中，直接返回（避免重复移除）
        if (!iconRegistry.containsKey(threadKey)) {
            log.debug("线程[{}]：图标不在注册表中，无需移除", threadKey);
            return;
        }
        // 判断当前线程是否为EDT，避免在EDT中调用invokeAndWait导致死锁
        if (SwingUtilities.isEventDispatchThread()) {
            // 如果当前已是EDT，直接执行任务（无需通过invokeAndWait）
            shutdownTrayIconTask();
        } else {
            try {
                SwingUtilities.invokeAndWait(this::shutdownTrayIconTask);
            } catch (InterruptedException ignored) {
            } catch (InvocationTargetException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private synchronized void shutdownTrayIconTask() {
        // 双重校验：确保图标仍存在且系统托盘可用
        if (trayIcon == null) {
            log.debug("线程[{}]：图标已释放或未创建，跳过移除", threadKey);
            iconRegistry.remove(threadKey); // 同步清理注册表
            return;
        }
        // 同步操作systemTray，避免并发冲突
        synchronized (systemTray) {
            try {
                debouncer.destroy();
                pop.setVisible(false);
                trayIcon.setPopupMenu(null);
                // 关键2：小延迟，让系统消息处理完（避免崩溃）
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                }
                // 先从系统托盘移除图标（native操作）
                systemTray.remove(trayIcon);
//                log.debug("线程[{}]：系统托盘已移除图标", threadKey);

                // 再清理本地资源
                trayIcon = null;

                // 最后从注册表移除
                iconRegistry.remove(threadKey);
                log.debug("线程[{}]：图标完全移除，当前总数: {}", threadKey, iconRegistry.size());

            } catch (Throwable e) {
                // 捕获所有异常（包括native层可能抛出的Error）
                log.error("线程[{}]：移除图标时发生异常", threadKey, e);
                // 即使失败，也强制清理注册表，避免状态不一致
                iconRegistry.remove(threadKey);
            }
        }
    }

    public void setPoPTitle(String... title) {
        if (pop == null || title == null || title.length == 0) {
            return;
        }
        if (headerPanel == null) {
            headerPanel = createHeaderPanel();
            pop.add(headerPanel, 0);
            pop.add(Box.createVerticalStrut(4), 1);
        }
        String platform = title.length > 1 ? title[0] : "";
        String name = title.length > 1 ? title[1] : title[0];
        // 常驻入口的第二个参数是操作提示，不适合作为标题
        if (name != null && name.startsWith("右键")) {
            platform = title[0];
            name = "控制面板";
        }
        if (title.length > 2) {
            StringBuilder extra = new StringBuilder(name);
            for (int i = 2; i < title.length; i++) {
                extra.append(" · ").append(title[i]);
            }
            name = extra.toString();
        }
        headerPlatform.setText(platform == null ? "" : platform.trim());
        headerPlatform.setVisible(headerPlatform.getText().length() > 0);
        headerName.setText(ellipsis(name == null ? "" : name.trim(), 10));
        headerName.setToolTipText(name);
        updateHeaderBadge();
        pop.revalidate();
        pop.repaint();
    }

    private JPanel createHeaderPanel() {
        JPanel header = new JPanel(new BorderLayout(0, 2)) {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                GradientPaint paint = new GradientPaint(0, 0, new Color(17, 24, 39), getWidth(), getHeight(), new Color(30, 64, 175));
                g2.setPaint(paint);
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
                g2.setColor(new Color(96, 165, 250, 120));
                g2.fillRoundRect(0, 0, 3, getHeight(), 3, 3);
                g2.dispose();
                super.paintComponent(g);
            }
        };
        header.setOpaque(false);
        header.setBorder(new EmptyBorder(11, 14, 11, 12));
        header.setPreferredSize(new Dimension(MENU_WIDTH - 4, 64));
        header.setMaximumSize(new Dimension(Integer.MAX_VALUE, 64));
        header.setAlignmentX(Component.LEFT_ALIGNMENT);

        JPanel textPanel = new JPanel();
        textPanel.setOpaque(false);
        textPanel.setLayout(new BoxLayout(textPanel, BoxLayout.Y_AXIS));

        headerPlatform = new JLabel();
        headerPlatform.setFont(new Font("Microsoft YaHei UI", Font.BOLD, 11));
        headerPlatform.setForeground(new Color(147, 197, 253));
        headerPlatform.setAlignmentX(Component.LEFT_ALIGNMENT);

        headerName = new JLabel();
        headerName.setFont(new Font("Microsoft YaHei UI", Font.BOLD, 16));
        headerName.setForeground(Color.WHITE);
        headerName.setAlignmentX(Component.LEFT_ALIGNMENT);

        textPanel.add(headerPlatform);
        textPanel.add(Box.createVerticalStrut(3));
        textPanel.add(headerName);

        JLabel liveBadge = new JLabel("未开播");
        headerBadge = liveBadge;
        liveBadge.setFont(new Font("Microsoft YaHei UI", Font.BOLD, 10));
        liveBadge.setBorder(new EmptyBorder(3, 8, 3, 8));
        liveBadge.setOpaque(true);
        liveBadge.setHorizontalAlignment(SwingConstants.CENTER);
        liveBadge.setVerticalAlignment(SwingConstants.CENTER);
        applyBadgeStyle(false, false);

        JPanel badgeWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        badgeWrap.setOpaque(false);
        badgeWrap.add(liveBadge);

        header.add(textPanel, BorderLayout.CENTER);
        header.add(badgeWrap, BorderLayout.EAST);
        return header;
    }

    /** 右上角状态：录制中(红) > 已开播(绿) > 未开播(灰)。 */
    private void updateHeaderBadge() {
        if (headerBadge == null) {
            return;
        }
        boolean isRecording = recording;
        boolean isLiving = livingStarted;
        Runnable task = () -> applyBadgeStyle(isLiving, isRecording);
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
        } else {
            SwingUtilities.invokeLater(task);
        }
    }

    private void applyBadgeStyle(boolean isLiving, boolean isRecording) {
        if (headerBadge == null) {
            return;
        }
        if (isRecording) {
            headerBadge.setText("录制中");
            headerBadge.setBackground(new Color(153, 27, 27));
            headerBadge.setForeground(new Color(254, 202, 202));
        } else if (isLiving) {
            headerBadge.setText("已开播");
            headerBadge.setBackground(new Color(22, 101, 52));
            headerBadge.setForeground(new Color(187, 247, 208));
        } else {
            headerBadge.setText("未开播");
            headerBadge.setBackground(new Color(51, 65, 85));
            headerBadge.setForeground(new Color(203, 213, 225));
        }
        headerBadge.setToolTipText(headerBadge.getText());
        if (headerBadge.getParent() != null) {
            headerBadge.getParent().revalidate();
        }
        headerBadge.repaint();
    }

    private String ellipsis(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text == null ? "" : text;
        }
        return text.substring(0, Math.max(1, maxLength - 1)) + "…";
    }

    private JMenuItem createMenuItem(String text, Color hoverColor, Font font) {
        boolean danger = "退出监听".equals(text);
        Color accent = danger ? MENU_DANGER : (hoverColor == null ? MENU_ACCENT : hoverColor);
        TrayMenuItem item = new TrayMenuItem(text, accent, danger);
        item.setFont(font == null ? MENU_FONT : (font.isBold() ? MENU_FONT_BOLD : MENU_FONT));
        item.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                pop.setVisible(false);
            }
        });
        return item;
    }

    private JLabel createSectionLabel(String text) {
        JLabel label = new JLabel(text);
        label.setFont(new Font("Microsoft YaHei UI", Font.BOLD, 11));
        label.setForeground(new Color(148, 163, 184));
        label.setBorder(new EmptyBorder(8, 12, 4, 0));
        label.setPreferredSize(new Dimension(MENU_WIDTH - 4, 24));
        label.setMaximumSize(new Dimension(Integer.MAX_VALUE, 24));
        label.setMinimumSize(new Dimension(10, 24));
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        return label;
    }

    private JPanel createDivider() {
        JPanel line = new JPanel();
        line.setBackground(new Color(238, 242, 248));
        line.setPreferredSize(new Dimension(MENU_WIDTH - 20, 1));
        line.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
        line.setMinimumSize(new Dimension(10, 1));
        line.setAlignmentX(Component.LEFT_ALIGNMENT);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(false);
        wrap.setBorder(new EmptyBorder(5, 10, 5, 10));
        wrap.add(line);
        wrap.setAlignmentX(Component.LEFT_ALIGNMENT);
        wrap.setMaximumSize(new Dimension(Integer.MAX_VALUE, 11));
        return wrap;
    }

    /**
     * 菜单项：固定高度、圆角 hover、左侧线性小图标。
     * 不依赖系统 LAF，避免 Windows 默认菜单的蓝色边框和灰底。
     */
    private class TrayMenuItem extends JMenuItem {
        private final Color accent;
        private final boolean danger;
        private boolean hover;

        TrayMenuItem(String text, Color accent, boolean danger) {
            super(text);
            this.accent = accent;
            this.danger = danger;
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setForeground(danger ? MENU_DANGER : MENU_TEXT);
            setHorizontalAlignment(SwingConstants.LEFT);
            setIconTextGap(11);
            setBorder(new EmptyBorder(0, 10, 0, 10));
            setPreferredSize(new Dimension(MENU_WIDTH - 4, MENU_ITEM_HEIGHT));
            setMaximumSize(new Dimension(Integer.MAX_VALUE, MENU_ITEM_HEIGHT));
            setMinimumSize(new Dimension(10, MENU_ITEM_HEIGHT));
            setAlignmentX(Component.LEFT_ALIGNMENT);
            setIcon(new TrayVectorIcon(text, accent));
            addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    hover = true;
                    setForeground(danger ? MENU_DANGER : accent);
                    repaint();
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    hover = false;
                    setForeground(danger ? MENU_DANGER : MENU_TEXT);
                    repaint();
                }
            });
            addChangeListener(e -> {
                if (isArmed()) {
                    hover = true;
                } else if (!getModel().isRollover()) {
                    hover = false;
                }
                repaint();
            });
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            if (hover || getModel().isArmed() || getModel().isSelected()) {
                g2.setColor(danger ? MENU_DANGER_HOVER : MENU_HOVER);
                g2.fillRoundRect(3, 2, getWidth() - 6, getHeight() - 4, 9, 9);
            }
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** 轻量矢量图标，避免给托盘菜单额外引入图片资源。 */
    private static class TrayVectorIcon implements Icon {
        private final String type;
        private final Color color;

        TrayVectorIcon(String type, Color color) {
            this.type = type;
            this.color = color;
        }

        @Override
        public int getIconWidth() {
            return 18;
        }

        @Override
        public int getIconHeight() {
            return 18;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g2.setColor(color);
            g2.setStroke(new BasicStroke(1.6f));

            if (type.contains("监控")) {
                g2.drawRoundRect(x + 2, y + 2, 14, 10, 4, 4);
                g2.fillRoundRect(x + 5, y + 5, 8, 4, 3, 3);
                g2.drawLine(x + 9, y + 12, x + 9, y + 15);
                g2.drawLine(x + 6, y + 15, x + 12, y + 15);
            } else if (type.contains("退出") || type.contains("停止")) {
                g2.drawArc(x + 3, y + 2, 12, 13, 300, 300);
                g2.drawLine(x + 9, y + 1, x + 9, y + 8);
            } else if (type.contains("直播间")) {
                g2.drawRoundRect(x + 2, y + 3, 12, 12, 3, 3);
                g2.drawLine(x + 8, y + 9, x + 14, y + 3);
                g2.drawLine(x + 10, y + 3, x + 14, y + 3);
                g2.drawLine(x + 14, y + 3, x + 14, y + 7);
            } else if (type.contains("FLV") || type.contains("播放")) {
                g2.drawRoundRect(x + 2, y + 3, 14, 12, 4, 4);
                int[] xs = {x + 7, x + 13, x + 7};
                int[] ys = {y + 6, y + 9, y + 12};
                g2.fillPolygon(xs, ys, 3);
            } else if (type.contains("解析")) {
                g2.drawRoundRect(x + 3, y + 2, 11, 14, 3, 3);
                g2.drawLine(x + 6, y + 6, x + 11, y + 6);
                g2.drawLine(x + 6, y + 9, x + 9, y + 9);
                g2.drawOval(x + 9, y + 8, 7, 7);
                g2.drawLine(x + 15, y + 14, x + 17, y + 16);
            } else {
                g2.drawOval(x + 4, y + 4, 10, 10);
                g2.fillOval(x + 7, y + 7, 4, 4);
            }
            g2.dispose();
        }
    }

    /** 圆角描边，覆盖系统 LAF 默认的蓝色菜单边框。 */
    private static class RoundedLineBorder extends AbstractBorder {
        private final Color color;
        private final int radius;

        RoundedLineBorder(Color color, int radius) {
            this.color = color;
            this.radius = radius;
        }

        @Override
        public Insets getBorderInsets(Component c) {
            return new Insets(1, 1, 1, 1);
        }

        @Override
        public Insets getBorderInsets(Component c, Insets insets) {
            insets.set(1, 1, 1, 1);
            return insets;
        }

        @Override
        public boolean isBorderOpaque() {
            return false;
        }

        @Override
        public void paintBorder(Component c, Graphics g, int x, int y, int width, int height) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(color);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(new RoundRectangle2D.Float(x + 0.5f, y + 0.5f, width - 1f, height - 1f, radius, radius));
            g2.dispose();
        }
    }

    /** 仅供样式覆盖，菜单本身的圆角由边框负责。 */
    private static class TrayPopupMenu extends JPopupMenu {
    }

    private void addActionListener(JPopupMenu pop) {
        startRecordMenu = createMenuItem("开始录制", MENU_ACCENT, null);
        stopRecordMenu = createMenuItem("停止录制", new Color(234, 88, 12), null);
        closeMenu = createMenuItem("退出监听", MENU_DANGER, MENU_FONT_BOLD);
        openRoomMenu = createMenuItem("进入直播间", MENU_ACCENT, null);
        playFlvVideo = createMenuItem("FLV播放器", MENU_ACCENT, null);
        openMonitorMenu = createMenuItem("监控界面", MENU_ACCENT, MENU_FONT_BOLD);
        douyinVideoParseVideoMenu = createMenuItem("抖音作品解析", MENU_ACCENT, null);

        pop.add(createSectionLabel("快捷操作"));
        pop.add(openMonitorMenu);
        pop.add(closeMenu);
        pop.add(createDivider());
        pop.add(createSectionLabel("工具"));
        pop.add(openRoomMenu);
        pop.add(playFlvVideo);
        pop.add(douyinVideoParseVideoMenu);

        douyinVideoParseVideoMenu.addActionListener(e -> {
            debouncer.debounce(() -> {
                if (clickListener != null) {
                    String url = clickListener.openDouYinVideoParse(e);
                    if (url != null) {
                        log.debug("点击事件: 打开网页>" + url);
                        openWebpage(url);
                    }
                }
            });
        });
        openMonitorMenu.addActionListener(e -> {
            debouncer.debounce(() -> {
                if (clickListener != null) {
                    String url = clickListener.openMonitor(e);
                    if (url != null) {
                        log.debug("点击事件: 打开网页>" + url);
                        openWebpage(url);
                    }
                }
            });
        });
        startRecordMenu.addActionListener(e -> {
            debouncer.debounce(() -> {
                if (clickListener == null || clickListener.startRecordClick(e)) {
                    log.debug("点击事件: 开始录制");
                    setStartRecordStatue(true);
                }
            });
        });
        stopRecordMenu.addActionListener(e -> {
            debouncer.debounce(() -> {
                if (clickListener == null || clickListener.stopRecordClick(e)) {
                    log.debug("点击事件: 停止录制");
                    setStartRecordStatue(false);
                }
            });
        });
        closeMenu.addActionListener(e -> {
            debouncer.debounce(() -> {
                if (clickListener == null || clickListener.closeClick(e)) {
                    log.debug("点击事件: 程序退出");
                    System.exit(0);
                }
            });
        });
        openRoomMenu.addActionListener(e -> {
            debouncer.debounce(() -> {
                if (clickListener != null) {
                    String url = clickListener.openWebClick(e);
                    if (url != null) {
                        log.debug("点击事件: 打开网页>" + url);
                        openWebpage(url);
                    }
                }
            });
        });
        playFlvVideo.addActionListener(e -> {
            debouncer.debounce(() -> {
                if (clickListener != null) {
                    String url = clickListener.playVideo(e);
                    if (url != null) {
                        log.debug("点击事件: 播放视频>" + url);
                        openWebpage(url);
                    }
                }
            });
        });
    }


    public void setStartLivingImage(boolean startLiving) {
        livingStarted = startLiving;
        updateHeaderBadge();
        if (startLiving) {
            setTrayIconImage("/logo-running.png");
        } else {
            setTrayIconImage("/logo.png");
        }
    }


    public void setStartRecordStatue(Boolean startRecordStatue) {
        recording = Boolean.TRUE.equals(startRecordStatue);
        pop.remove(startRecordMenu);
        pop.remove(stopRecordMenu);
        if (Boolean.TRUE.equals(startRecordStatue)) {
            insertBeforeCloseMenu(stopRecordMenu);
            setTrayIconImage("/logo-recording.png");
        } else if (Boolean.FALSE.equals(startRecordStatue)) {
            insertBeforeCloseMenu(startRecordMenu);
            setTrayIconImage("/logo-running.png");
        }
        updateHeaderBadge();
    }

    /** 录制项固定放在「快捷操作」分组内，避免追加到菜单末尾。 */
    private void insertBeforeCloseMenu(JMenuItem item) {
        int index = -1;
        for (int i = 0; i < pop.getComponentCount(); i++) {
            if (pop.getComponent(i) == closeMenu) {
                index = i;
                break;
            }
        }
        if (index >= 0) {
            pop.insert(item, index);
        } else {
            pop.add(item);
        }
    }

    public void setMenuVisible(JMenuItem item, boolean menuVisible) {
        if (item != null) {
            if (menuVisible) {
                if (item == startRecordMenu || item == stopRecordMenu) {
                    insertBeforeCloseMenu(item);
                } else {
                    pop.add(item);
                }
            } else {
                pop.remove(item);
            }
        }
    }


    /**
     * 打开指定路径的目录
     *
     * @param directoryPath 目录路径
     */
    public static void openDirectory(String directoryPath) {
        File directory = new File(directoryPath);

        // 检查目录是否存在且为目录类型
        if (!directory.exists() || !directory.isDirectory()) {
            log.warn("错误：指定路径不存在或不是一个目录 - " + directoryPath);
            return;
        }

        // 检查当前系统是否支持Desktop API
        if (!Desktop.isDesktopSupported()) {
            log.warn("错误：当前系统不支持桌面操作");
            return;
        }

        Desktop desktop = Desktop.getDesktop();
        try {
            // 打开指定目录
            desktop.open(directory);
            log.debug("成功打开目录：" + directoryPath);
        } catch (IOException e) {
            log.error("错误：无法打开目录 - " + ThrowableUtil.getAllCauseMessage(e));
        }
    }

    public static void openWebpage(String url) {
        try {
            // 获取操作系统名称
            String os = System.getProperty("os.name").toLowerCase();
            Runtime rt = Runtime.getRuntime();

            if (os.contains("win")) {
                // Windows系统使用rundll32命令调用浏览器
                rt.exec("rundll32 url.dll,FileProtocolHandler " + url);
            } else if (os.contains("mac")) {
                // macOS系统使用open命令
                rt.exec("open " + url);
            } else if (os.contains("nix") || os.contains("nux")) {
                // Linux/Unix系统尝试多种浏览器
                String[] browsers = {"xdg-open", "firefox", "chrome", "mozilla"};
                boolean opened = false;

                for (String browser : browsers) {
                    try {
                        rt.exec(new String[]{browser, url});
                        opened = true;
                        break;
                    } catch (IOException e) {
                        // 尝试下一个浏览器
                    }
                }

                if (!opened) {
                    log.error("openWebpage无法找到合适的浏览器来打开网页");
                }
            } else {
                log.error("openWebpage不支持的操作系统");
            }
        } catch (Exception e) {
            log.error("openWebpage打开网页时出错: " + ThrowableUtil.getAllCauseMessage(e));
        }
    }

    public interface ClickListener {
        default boolean startRecordClick(ActionEvent e) {
            return true;
        }

        default boolean stopRecordClick(ActionEvent e) {
            return true;
        }

        default boolean closeClick(ActionEvent e) {
            return true;
        }

        default String openWebClick(ActionEvent e) {
            return null;
        }

        default String playVideo(ActionEvent e) {
            return null;
        }

        default String openMonitor(ActionEvent e) {
            return null;
        }

        default String openDouYinVideoParse(ActionEvent e) {
            return null;
        }

        //任务栏图标点击事件
        void iconClick(ActionEvent e);
    }

    public static void main(String[] args) {
        TrayIconUtil iconUtil = new TrayIconUtil("测试");
        System.out.println(1);
        iconUtil.getPop().add(iconUtil.getStartRecordMenu());
        System.out.println(2);
        iconUtil.notifyMessage("这是测试通知");
        System.out.println(3);
        iconUtil.getPop().add(iconUtil.getStopRecordMenu());
        System.out.println(4);
        new Thread(() -> {
            iconUtil.notifyMessage("123");
            iconUtil.shutdown();
        }).start();
        System.out.println(5);
    }

}
