package fr.diolum.diskimage;

import java.awt.Color;
import java.util.Locale;
import javax.swing.UIManager;
import javax.swing.plaf.ColorUIResource;

/**
 * Window colours, light or dark. Dark mode follows the macOS setting (Appearance: Dark); Java's default
 * look colours lists and fields badly in dark mode, so they are set here. The property
 * -Ddiskimage.theme=clair or sombre forces one or the other.
 */
final class Theme {
    private Theme() { }

    static boolean dark;

    /** Reads the system setting; call it before creating the window. */
    static void detect() {
        String forced = System.getProperty("diskimage.theme", "").toLowerCase(Locale.ROOT);
        if (forced.startsWith("sombre") || forced.startsWith("dark")) dark = true;
        else if (forced.startsWith("clair") || forced.startsWith("light")) dark = false;
        else if (Icons.MAC) {
            try {
                Process p = new ProcessBuilder("defaults", "read", "-g", "AppleInterfaceStyle").redirectErrorStream(true).start();
                byte[] b = new byte[64];
                int n = p.getInputStream().read(b);
                p.waitFor();
                dark = n > 0 && new String(b, 0, n, "UTF-8").trim().equalsIgnoreCase("Dark");
            } catch (Exception e) {
                dark = false;
            }
        }
        if (Icons.MAC) System.setProperty("apple.awt.application.appearance", dark ? "NSAppearanceNameDarkAqua" : "NSAppearanceNameAqua");
    }

    /** Colours of the components Swing draws (lists, trees, fields, text) in dark mode. */
    static void apply() {
        if (!dark) return;
        ColorUIResource bg = res(window()), content = res(content()), text = res(text()), sel = res(selection()), white = res(Color.WHITE),
                field = res(field()), dis = res(secondary());
        String[] backgrounds = { "Panel.background", "OptionPane.background", "ScrollPane.background", "SplitPane.background",
                "Viewport.background", "ToolBar.background", "Label.background", "CheckBox.background", "RadioButton.background",
                "Slider.background", "ProgressBar.background", "TabbedPane.background", "MenuBar.background" };
        for (String k : backgrounds) UIManager.put(k, bg);
        String[] contents = { "Table.background", "List.background", "Tree.background", "Tree.textBackground", "TextArea.background",
                "EditorPane.background", "TextPane.background", "FileChooser.listViewBackground" };
        for (String k : contents) UIManager.put(k, content);
        String[] texts = { "Label.foreground", "Table.foreground", "List.foreground", "Tree.foreground", "Tree.textForeground",
                "TextArea.foreground", "TextField.foreground", "FormattedTextField.foreground", "PasswordField.foreground",
                "EditorPane.foreground", "TextPane.foreground", "CheckBox.foreground", "RadioButton.foreground", "OptionPane.messageForeground",
                "TitledBorder.titleColor", "ToggleButton.foreground", "Button.foreground", "ComboBox.foreground", "TableHeader.foreground",
                "TextArea.caretForeground", "TextField.caretForeground", "TextPane.caretForeground", "EditorPane.caretForeground" };
        for (String k : texts) UIManager.put(k, text);
        String[] fields = { "TextField.background", "FormattedTextField.background", "PasswordField.background", "ComboBox.background" };
        for (String k : fields) UIManager.put(k, field);
        String[] sels = { "Table.selectionBackground", "List.selectionBackground", "Tree.selectionBackground", "TextArea.selectionBackground",
                "TextField.selectionBackground", "TextPane.selectionBackground", "EditorPane.selectionBackground" };
        for (String k : sels) UIManager.put(k, sel);
        String[] selTexts = { "Table.selectionForeground", "List.selectionForeground", "Tree.selectionForeground",
                "TextArea.selectionForeground", "TextField.selectionForeground", "TextPane.selectionForeground", "EditorPane.selectionForeground" };
        for (String k : selTexts) UIManager.put(k, white);
        UIManager.put("Label.disabledForeground", dis);
        UIManager.put("Table.gridColor", res(border()));
        UIManager.put("Tree.selectionBorderColor", sel);
        UIManager.put("ToolTip.background", res(new Color(60, 60, 64)));
        UIManager.put("ToolTip.foreground", text);
        UIManager.put("Separator.foreground", res(border()));
    }

    private static ColorUIResource res(Color c) { return new ColorUIResource(c); }

    /** Background of the window and the bars. */
    static Color window() { return dark ? new Color(44, 44, 46) : UIManager.getColor("Panel.background"); }

    /** Background of the lists. */
    static Color content() { return dark ? new Color(30, 30, 31) : Color.WHITE; }

    /** Every other row in the lists. */
    static Color stripe() { return dark ? new Color(39, 39, 41) : new Color(244, 245, 245); }

    /** Left column. */
    static Color sidebar() { return dark ? new Color(38, 38, 40) : new Color(236, 236, 238); }

    static Color text() { return dark ? new Color(228, 228, 230) : Color.BLACK; }

    /** Secondary text (type, date in the sidebar). */
    static Color secondary() { return dark ? new Color(152, 152, 158) : new Color(110, 110, 115); }

    static Color field() { return dark ? new Color(58, 58, 60) : UIManager.getColor("TextField.background"); }

    static Color border() { return dark ? new Color(255, 255, 255, 28) : new Color(0, 0, 0, 40); }

    static Color selection() { return new Color(10, 95, 214); }

    /** Hover over a toolbar button. */
    static Color hover(boolean pressed) {
        int a = pressed ? 46 : 24;
        return dark ? new Color(255, 255, 255, a) : new Color(0, 0, 0, a - 6);
    }

    /** HTML colour (#rrggbb) of the secondary text. */
    static String secondaryHtml() {
        Color c = secondary();
        return String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
    }
}
