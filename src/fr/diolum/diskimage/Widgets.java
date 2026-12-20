package fr.diolum.diskimage;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Component;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.List;
import javax.swing.AbstractButton;
import javax.swing.Action;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingConstants;
import javax.swing.UIManager;

/** Interface components: a switch, a toolbar button, a clickable path bar. */
final class Widgets {
    private Widgets() { }

    static Color accent() {
        Color c = UIManager.getColor("Component.accentColor");
        if (c == null) c = Icons.MAC ? new Color(52, 199, 89) : new Color(0, 120, 215);
        return c;
    }

    /** On / off switch, driven by a stateful action (Action.SELECTED_KEY). */
    static final class Switch extends JComponent {
        private static final long serialVersionUID = 1L;
        private final Action action;

        Switch(Action a) {
            action = a;
            setFocusable(true);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setToolTipText((String) a.getValue(Action.SHORT_DESCRIPTION));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) {
                    if (isEnabled()) flip();
                }
            });
            getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "flip");
            getActionMap().put("flip", new javax.swing.AbstractAction() {
                private static final long serialVersionUID = 1L;

                @Override public void actionPerformed(ActionEvent e) { flip(); }
            });
            a.addPropertyChangeListener(e -> repaint());
        }

        boolean on() { return Boolean.TRUE.equals(action.getValue(Action.SELECTED_KEY)); }

        private void flip() {
            action.putValue(Action.SELECTED_KEY, !on());
            action.actionPerformed(new ActionEvent(this, ActionEvent.ACTION_PERFORMED, "flip"));
            repaint();
        }

        @Override public Dimension getPreferredSize() { return new Dimension(44, 26); }

        @Override public Dimension getMaximumSize() { return getPreferredSize(); }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = 40, h = 22, x = (getWidth() - w) / 2, y = (getHeight() - h) / 2;
            boolean on = on();
            g.setColor(on ? accent() : Theme.dark ? new Color(84, 84, 88) : new Color(190, 190, 195));
            g.fillRoundRect(x, y, w, h, h, h);
            int k = h - 4, kx = on ? x + w - k - 2 : x + 2;
            g.setColor(Theme.dark ? new Color(255, 255, 255, 40) : new Color(0, 0, 0, 45));
            g.fillOval(kx, y + 3, k, k);
            g.setColor(Color.WHITE);
            g.fillOval(kx, y + 2, k, k);
            if (isFocusOwner()) {
                g.setColor(new Color(accent().getRed(), accent().getGreen(), accent().getBlue(), 120));
                g.setStroke(new BasicStroke(2f));
                g.drawRoundRect(x - 2, y - 2, w + 3, h + 3, h + 4, h + 4);
            }
            g.dispose();
        }
    }

    /** A flat toolbar button: an icon above a short label, as in the Finder. */
    /** A toolbar button sized to its contents, whatever the system look. */
    static final class ToolButton extends JButton {
        private static final long serialVersionUID = 1L;

        ToolButton(Action a) { super(a); }

        @Override public java.awt.Dimension getPreferredSize() {
            String t = getText();
            int iw = getIcon() == null ? 16 : getIcon().getIconWidth(), ih = getIcon() == null ? 16 : getIcon().getIconHeight();
            if (t == null || t.isEmpty()) return new java.awt.Dimension(iw + 14, ih + 10);
            int tw = getFontMetrics(getFont()).stringWidth(t);
            Insets in = getInsets();
            int w = Math.max(iw, tw) + Math.max(12, in.left + in.right) + 4;
            return new java.awt.Dimension(w, ih + getFontMetrics(getFont()).getHeight() + 8);
        }

        @Override public java.awt.Dimension getMinimumSize() { return getPreferredSize(); }

        /** Hover and press drawn here: the buttons' native background clashes with the bar, especially in dark mode. */
        @Override protected void paintComponent(java.awt.Graphics g0) {
            javax.swing.ButtonModel m = getModel();
            if (isEnabled() && (m.isRollover() || m.isPressed() || m.isSelected())) {
                java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
                g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(Theme.hover(m.isPressed() || m.isSelected()));
                g.fillRoundRect(1, 1, getWidth() - 2, getHeight() - 2, 8, 8);
                g.dispose();
            }
            super.paintComponent(g0);
        }

        @Override public java.awt.Dimension getMaximumSize() { return getPreferredSize(); }
    }

    static JButton tool(Action a, String iconName, String label) {
        JButton b = new ToolButton(a);
        b.setText(label);
        b.setIcon(Icons.get(iconName, 22));
        b.setVerticalTextPosition(SwingConstants.BOTTOM);
        b.setHorizontalTextPosition(SwingConstants.CENTER);
        b.setFont(b.getFont().deriveFont(11f));
        flat(b);
        b.setMargin(new Insets(2, 3, 2, 3));
        b.putClientProperty("toolLabel", label);
        String tip = (String) a.getValue(Action.NAME);
        b.setToolTipText(tip);
        return b;
    }

    /** Shows or hides the text under the icons of the buttons made by tool(). */
    static void toolLabels(java.awt.Container c, boolean on) {
        for (Component k : c.getComponents()) {
            if (k instanceof AbstractButton && ((AbstractButton) k).getClientProperty("toolLabel") != null) {
                AbstractButton b = (AbstractButton) k;
                b.setText(on ? (String) b.getClientProperty("toolLabel") : null);
                b.setMargin(on ? new Insets(2, 3, 2, 3) : new Insets(4, 6, 4, 6));
            } else if (k instanceof java.awt.Container) {
                toolLabels((java.awt.Container) k, on);
            }
        }
    }

    /** A small icon-only button (back, forward...). */
    static JButton iconButton(Action a, String iconName) {
        JButton b = new ToolButton(a);
        b.setText(null);
        b.setIcon(Icons.get(iconName, 18));
        b.setToolTipText((String) a.getValue(Action.NAME));
        flat(b);
        b.setMargin(new Insets(4, 6, 4, 6));
        return b;
    }

    static void flat(final AbstractButton b) {
        b.setFocusable(false);
        b.setBorderPainted(false);
        b.setContentAreaFilled(false);
        b.setOpaque(false);
        b.setMargin(new Insets(2, 6, 2, 6));
        b.setRolloverEnabled(true);
    }

    /** Path bar: partition > folder > subfolder; a click on an item goes there, a click beside it lets you type. */
    static final class PathBar extends JPanel {
        private static final long serialVersionUID = 1L;

        interface Listener {
            void go(String location);
        }

        private final JPanel crumbs = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        private final JTextField field = new JTextField();
        private final Listener listener;
        private String location = "";

        PathBar(Listener l) {
            super(new java.awt.CardLayout());
            listener = l;
            crumbs.setOpaque(false);
            JPanel wrap = new JPanel(new java.awt.BorderLayout());
            wrap.setOpaque(false);
            wrap.add(crumbs, java.awt.BorderLayout.CENTER);
            add(wrap, "crumbs");
            add(field, "field");
            setOpaque(false);
            wrap.setCursor(Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR));
            wrap.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) { edit(); }
            });
            field.addActionListener(new ActionListener() {
                @Override public void actionPerformed(ActionEvent e) {
                    String t = field.getText().trim();
                    showCrumbs();
                    listener.go(t);
                }
            });
            field.addFocusListener(new FocusAdapter() {
                @Override public void focusLost(FocusEvent e) { showCrumbs(); }
            });
            field.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "cancel");
            field.getActionMap().put("cancel", new javax.swing.AbstractAction() {
                private static final long serialVersionUID = 1L;

                @Override public void actionPerformed(ActionEvent e) { showCrumbs(); }
            });
            setPreferredSize(new Dimension(200, 28));
        }

        void edit() {
            field.setText(location);
            ((java.awt.CardLayout) getLayout()).show(this, "field");
            field.requestFocusInWindow();
            field.selectAll();
        }

        private void showCrumbs() { ((java.awt.CardLayout) getLayout()).show(this, "crumbs"); }

        /** parts: displayed labels; targets: the location of each (partition:/path); icons: the icon of each. */
        void set(String loc, List<String> parts, List<String> targets, List<Icon> icons) {
            location = loc;
            crumbs.removeAll();
            for (int i = 0; i < parts.size(); i++) {
                if (i > 0) {
                    JLabel sep = new JLabel(" \u203A ");
                    sep.setForeground(UIManager.getColor("Label.disabledForeground"));
                    crumbs.add(sep);
                }
                final String target = targets.get(i);
                JButton b = new JButton(parts.get(i), icons.get(i));
                flat(b);
                b.setMargin(new Insets(2, 3, 2, 3));
                b.setIconTextGap(4);
                if (i == parts.size() - 1) b.setFont(b.getFont().deriveFont(Font.BOLD));
                b.addActionListener(new ActionListener() {
                    @Override public void actionPerformed(ActionEvent e) { listener.go(target); }
                });
                crumbs.add(b);
            }
            crumbs.revalidate();
            crumbs.repaint();
            showCrumbs();
        }
    }

    static JComponent spacer(int w) { return (JComponent) javax.swing.Box.createHorizontalStrut(w); }

    static JLabel caption(String s) {
        JLabel l = new JLabel(s);
        l.setFont(l.getFont().deriveFont(Font.BOLD, 11f));
        l.setForeground(UIManager.getColor("Label.disabledForeground"));
        l.setBorder(BorderFactory.createEmptyBorder(8, 10, 4, 6));
        return l;
    }

    /**
     * A cell of the icon view: the icon, and the name centered below on at most two lines. The text is drawn
     * directly, measured with the font, to fall exactly under the middle of the icon.
     */
    static final class IconCell extends javax.swing.JComponent implements javax.swing.ListCellRenderer<Entry> {
        private static final long serialVersionUID = 1L;
        private static final int TOP = 6, GAP = 4, SIDE = 5;
        private transient javax.swing.Icon icon;
        private String name = "";
        private boolean selected;
        private Color highlight = Color.BLUE, text = Color.BLACK, selectedText = Color.WHITE;

        @Override public Component getListCellRendererComponent(javax.swing.JList<? extends Entry> l, Entry e, int index, boolean sel,
                boolean focus) {
            icon = Icons.forEntry(e, 52);
            name = e.name;
            selected = sel;
            highlight = l.getSelectionBackground();
            selectedText = l.getSelectionForeground();
            text = l.getForeground();
            setFont(l.getFont());
            setToolTipText(e.name);
            return this;
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            try {
                Object hints = java.awt.Toolkit.getDefaultToolkit().getDesktopProperty("awt.font.desktophints");
                if (hints instanceof java.util.Map) g.addRenderingHints((java.util.Map<?, ?>) hints);
                else g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), y = TOP;
                if (icon != null) {
                    icon.paintIcon(this, g, (w - icon.getIconWidth()) / 2, y);
                    y += icon.getIconHeight() + GAP;
                }
                g.setFont(getFont());
                java.awt.FontMetrics fm = g.getFontMetrics();
                for (String line : wrap(name, fm, w - 2 * SIDE - 6)) {
                    int tw = fm.stringWidth(line), x = (w - tw) / 2;
                    if (selected) {
                        g.setColor(highlight);
                        g.fillRoundRect(x - 4, y, tw + 8, fm.getHeight(), 7, 7);
                    }
                    g.setColor(selected ? selectedText : text);
                    g.drawString(line, x, y + fm.getAscent());
                    y += fm.getHeight();
                }
            } finally {
                g.dispose();
            }
        }

        /** Breaks a name into at most two lines of max pixels; the second is shortened in its middle if it overflows. */
        static String[] wrap(String s, java.awt.FontMetrics fm, int max) {
            if (s.isEmpty() || fm.stringWidth(s) <= max) return new String[] { s };
            int cut = 1;
            while (cut < s.length() && fm.stringWidth(s.substring(0, cut + 1)) <= max) cut++;
            // Break preferably after a space, a hyphen or an underscore, or before a dot.
            for (int i = cut; i > cut / 2; i--) {
                char c = s.charAt(i - 1);
                if (c == ' ' || c == '-' || c == '_') {
                    cut = i;
                    break;
                }
                if (c == '.' && i - 1 > cut / 2) {
                    cut = i - 1;
                    break;
                }
            }
            String first = s.substring(0, cut).trim(), rest = s.substring(cut).trim();
            if (first.isEmpty()) return new String[] { middle(rest, fm, max) };
            return rest.isEmpty() ? new String[] { first } : new String[] { first, middle(rest, fm, max) };
        }

        /** Shortens an over-long text, keeping its start and its end (the extension). */
        private static String middle(String s, java.awt.FontMetrics fm, int max) {
            if (fm.stringWidth(s) <= max) return s;
            int head = s.length() / 2, tail = s.length() - head;
            while (head + tail > 2 && fm.stringWidth(s.substring(0, head) + "..." + s.substring(s.length() - tail)) > max) {
                if (head >= tail) head--;
                else tail--;
            }
            return s.substring(0, head) + "..." + s.substring(s.length() - tail);
        }
    }

    // ---------------------------------------------------------------- context menus

    /**
     * On Mac and in dark mode, context menus are drawn here rather than by the system look: depending on the
     * Java version, it leaves the hovered item without highlight, with text in the background colour. Background,
     * text and highlight come from Theme and so no longer depend on Java.
     */
    static void stylePopup(javax.swing.JPopupMenu menu) { stylePopup(menu, Theme.dark || Icons.MAC); }

    static void stylePopup(javax.swing.JPopupMenu menu, boolean drawn) {
        if (!drawn) return;
        Color back = Theme.dark ? new Color(50, 50, 53) : new Color(246, 246, 246);
        Color line = Theme.dark ? new Color(84, 84, 88) : new Color(205, 205, 208);
        menu.setUI(new javax.swing.plaf.basic.BasicPopupMenuUI());
        menu.setOpaque(true);
        menu.setBackground(back);
        menu.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(line), BorderFactory.createEmptyBorder(4, 0, 4, 0)));
        Component[] items = menu.getComponents();
        for (int i = 0; i < items.length; i++) {
            if (items[i] instanceof javax.swing.JMenuItem) {
                javax.swing.JMenuItem it = (javax.swing.JMenuItem) items[i];
                it.setUI(new DrawnItemUI());
                it.setOpaque(true);
                it.setBackground(back);
                it.setForeground(Theme.text());
                it.setBorderPainted(false);
                it.setBorder(BorderFactory.createEmptyBorder(4, 14, 4, 14));
            } else if (items[i] instanceof javax.swing.JSeparator || items[i] instanceof PopupLine) {
                menu.remove(i);
                menu.add(new PopupLine(back, line), i);
            }
        }
    }

    /** A menu item in Theme's colours: blue highlight and white text under the pointer. */
    private static final class DrawnItemUI extends javax.swing.plaf.basic.BasicMenuItemUI {
        @Override protected void installDefaults() {
            super.installDefaults();
            selectionBackground = Theme.selection();
            selectionForeground = Color.WHITE;
            disabledForeground = Theme.dark ? new Color(120, 120, 126) : new Color(165, 165, 170);
            acceleratorForeground = Theme.secondary();
            acceleratorSelectionForeground = Color.WHITE;
            acceleratorFont = menuItem.getFont();
            // On Mac shortcuts are written without a separator: ⌘I.
            if (Icons.MAC) acceleratorDelimiter = "";
        }

        @Override protected void paintText(Graphics g, javax.swing.JMenuItem item, java.awt.Rectangle r, String text) {
            // The text of a disabled item is drawn here: the base class looks up its colour in the system look.
            if (item.isEnabled()) {
                super.paintText(g, item, r, text);
                return;
            }
            Graphics2D g2 = (Graphics2D) g;
            Object old = g2.getRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(disabledForeground);
            g.setFont(item.getFont());
            g.drawString(text, r.x, r.y + g.getFontMetrics().getAscent());
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, old);
        }
    }

    /** A separator line of a context menu. */
    private static final class PopupLine extends JComponent {
        private static final long serialVersionUID = 1L;
        private final Color back, line;

        PopupLine(Color back, Color line) {
            this.back = back;
            this.line = line;
        }

        @Override public Dimension getPreferredSize() { return new Dimension(10, 9); }

        @Override protected void paintComponent(Graphics g) {
            g.setColor(back);
            g.fillRect(0, 0, getWidth(), getHeight());
            g.setColor(line);
            g.fillRect(10, getHeight() / 2, getWidth() - 20, 1);
        }
    }
}
