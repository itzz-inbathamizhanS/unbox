package dev.unbox.desktop.theme;

import com.formdev.flatlaf.FlatClientProperties;
import com.formdev.flatlaf.FlatDarkLaf;
import com.formdev.flatlaf.FlatLaf;
import com.formdev.flatlaf.FlatLightLaf;
import com.formdev.flatlaf.util.FontUtils;

import javax.swing.JButton;
import javax.swing.UIManager;
import javax.swing.plaf.FontUIResource;
import java.awt.Color;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.prefs.Preferences;

/**
 * Colours, type and look-and-feel defaults. Colour accessors follow the current theme, so anything that
 * reads them while painting never shows a stale colour after a toggle.
 */
public final class UnboxTheme {
    public static final Color EOSINE_PINK = Color.decode("#D96B8C");
    public static final Color EOSINE_PINK_DARK = Color.decode("#C25577");
    public static final Color NEUTRAL_GRAY = Color.decode("#B8BFCF");

    /** Space FlatLaf reserves around a control for its focus ring. Custom painting insets by the same amount. */
    public static final int FOCUS_WIDTH = 2;

    private record Palette(Color ground, Color surface, Color raised, Color raisedHover, Color field, Color line,
                           Color fieldLine, Color text, Color muted, Color pinkHover, Color pinkText,
                           Color silver, Color success, Color danger, Color warn, Color selection) {
    }

    private static final Palette LIGHT = new Palette(
            hex("#E9ECF2"), hex("#FBFCFE"), hex("#EDF0F5"), hex("#E2E6EE"), hex("#FFFFFF"), hex("#CDD3DF"),
            hex("#8C96AA"), hex("#262A35"), hex("#565E70"), hex("#CF5F82"), hex("#A6385C"),
            hex("#B8BFCF"), hex("#1F7049"), hex("#A8261D"), hex("#7E5206"), hex("#F6DCE5"));
    private static final Palette DARK = new Palette(
            hex("#1B1D25"), hex("#242731"), hex("#2F3341"), hex("#3A3F50"), hex("#1E2029"), hex("#3C4151"),
            hex("#6A7389"), hex("#ECEEF4"), hex("#A8B0C1"), hex("#E27F9D"), hex("#F2A0B9"),
            hex("#7A849A"), hex("#74CFA1"), hex("#FF9F94"), hex("#EDBE6F"), hex("#503242"));
    private static final Color ON_PINK = hex("#2B0F1A");
    private static final String PREF_DARK = "dark";

    private static volatile boolean darkMode = false;
    private static Font medium;
    private static Font heavy;
    private static boolean fontsLoaded;

    private UnboxTheme() {
    }

    private static Color hex(String s) {
        return Color.decode(s);
    }

    private static Palette p() {
        return darkMode ? DARK : LIGHT;
    }

    public static Color ground() {
        return p().ground;
    }

    public static Color surface() {
        return p().surface;
    }

    public static Color raised() {
        return p().raised;
    }

    public static Color field() {
        return p().field;
    }

    public static Color line() {
        return p().line;
    }

    public static Color fieldLine() {
        return p().fieldLine;
    }

    public static Color text() {
        return p().text;
    }

    public static Color muted() {
        return p().muted;
    }

    public static Color pink() {
        return EOSINE_PINK;
    }

    public static Color pinkHover() {
        return p().pinkHover;
    }

    public static Color onPink() {
        return ON_PINK;
    }

    public static Color pinkText() {
        return p().pinkText;
    }

    public static Color silver() {
        return p().silver;
    }

    public static Color success() {
        return p().success;
    }

    public static Color danger() {
        return p().danger;
    }

    public static Color warn() {
        return p().warn;
    }

    public static boolean isDarkMode() {
        return darkMode;
    }

    public static synchronized void apply(boolean dark) {
        darkMode = dark;
        loadFonts();
        // Extra defaults are folded into the look-and-feel's own table on every setup, so nothing lingers
        // from the previous theme.
        FlatLaf.setGlobalExtraDefaults(defaults());
        if (medium != null) {
            UIManager.put("defaultFont", new FontUIResource(font(13)));
        }
        if (dark) {
            FlatDarkLaf.setup();
        } else {
            FlatLightLaf.setup();
        }
    }

    /** The theme the user last chose; light when unknown. */
    public static boolean savedDark() {
        try {
            return Preferences.userNodeForPackage(UnboxTheme.class).getBoolean(PREF_DARK, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static void saveDark(boolean dark) {
        try {
            Preferences prefs = Preferences.userNodeForPackage(UnboxTheme.class);
            prefs.putBoolean(PREF_DARK, dark);
            prefs.flush();
        } catch (Exception ignored) {
            // Not being able to remember the theme is harmless
        }
    }

    public static Font font(int size) {
        loadFonts();
        return derive(medium, Font.PLAIN, size);
    }

    public static Font bold(int size) {
        loadFonts();
        return derive(heavy, Font.BOLD, size);
    }

    private static Font derive(Font base, int style, int size) {
        if (base != null) {
            // Composite font: characters the bundled face lacks (Tamil, CJK...) come from system fonts
            return FontUtils.getCompositeFont(base.getFamily(), style, size);
        }
        Font fallback = UIManager.getFont("Label.font");
        if (fallback == null) {
            fallback = new Font(Font.DIALOG, Font.PLAIN, 13);
        }
        return fallback.deriveFont(style, (float) size);
    }

    private static synchronized void loadFonts() {
        if (fontsLoaded) {
            return;
        }
        fontsLoaded = true;
        medium = register("/fonts/ZenKakuGothicNew-Medium.ttf");
        heavy = register("/fonts/ZenKakuGothicNew-Bold.ttf");
    }

    private static Font register(String resource) {
        try (InputStream in = UnboxTheme.class.getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            Font f = Font.createFont(Font.TRUETYPE_FONT, in);
            GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(f);
            return f;
        } catch (Exception | LinkageError e) {
            return null;
        }
    }

    private static Map<String, String> defaults() {
        Palette c = p();
        Map<String, String> d = new HashMap<>();
        d.put("@accentColor", css(EOSINE_PINK));
        d.put("@background", css(c.surface));
        d.put("@foreground", css(c.text));
        d.put("@componentBackground", css(c.field));
        d.put("@selectionBackground", css(c.selection));
        d.put("@selectionForeground", css(c.text));
        d.put("@selectionInactiveBackground", css(c.raised));
        d.put("@selectionInactiveForeground", css(c.text));

        d.put("Component.accentColor", css(EOSINE_PINK));
        d.put("Component.focusColor", css(EOSINE_PINK));
        d.put("Component.focusedBorderColor", css(EOSINE_PINK));
        d.put("Component.borderColor", css(c.fieldLine));
        d.put("Component.arc", "8");
        d.put("Component.focusWidth", String.valueOf(FOCUS_WIDTH));
        d.put("Component.innerFocusWidth", "0");
        d.put("Button.arc", "8");
        d.put("TextComponent.arc", "8");

        d.put("Button.background", css(c.raised));
        d.put("Button.foreground", css(c.text));
        d.put("Button.hoverBackground", css(c.raisedHover));
        d.put("Button.pressedBackground", css(c.raisedHover));
        d.put("Button.focusedBackground", css(c.raised));
        d.put("Button.borderWidth", "0");
        d.put("Button.default.background", css(EOSINE_PINK));
        d.put("Button.default.foreground", css(ON_PINK));
        d.put("Button.default.focusedBackground", css(EOSINE_PINK));
        d.put("Button.default.hoverBackground", css(c.pinkHover));
        d.put("Button.default.pressedBackground", css(c.pinkHover));
        d.put("Button.default.borderWidth", "0");
        d.put("ToggleButton.background", css(c.raised));
        d.put("ToggleButton.selectedBackground", css(c.field));
        d.put("ToggleButton.selectedForeground", css(c.text));
        d.put("ToggleButton.hoverBackground", css(c.raisedHover));

        d.put("CheckBox.icon.selectedBackground", css(EOSINE_PINK));
        d.put("CheckBox.icon.selectedBorderColor", css(EOSINE_PINK));
        d.put("CheckBox.icon.checkmarkColor", css(ON_PINK));

        d.put("ScrollBar.width", "10");
        d.put("ScrollBar.showButtons", "false");
        d.put("ScrollBar.thumbArc", "999");
        d.put("ScrollBar.thumbInsets", "2,2,2,2");

        d.put("Table.showHorizontalLines", "false");
        d.put("Table.showVerticalLines", "false");
        d.put("Table.intercellSpacing", "0,0");
        d.put("Table.background", css(c.surface));
        d.put("TableHeader.background", css(c.surface));
        d.put("TableHeader.separatorColor", css(c.surface));
        d.put("TableHeader.bottomSeparatorColor", css(c.line));

        d.put("ToolTip.background", css(c.raised));
        d.put("ToolTip.foreground", css(c.text));
        d.put("TitlePane.background", css(c.surface));
        d.put("TitlePane.foreground", css(c.text));

        d.put("Unbox.pink", css(EOSINE_PINK));
        d.put("Unbox.pinkHover", css(c.pinkHover));
        d.put("Unbox.onPink", css(ON_PINK));
        d.put("Unbox.surface", css(c.surface));
        d.put("Unbox.ground", css(c.ground));
        // Small buttons on the ground colour: whichever of field and raised stands out in this theme
        d.put("Unbox.onGround", css(darkMode ? c.raised : c.field));
        return d;
    }

    private static String css(Color c) {
        return String.format("#%06x", c.getRGB() & 0xFFFFFF);
    }

    public static JButton primaryButton(String label) {
        JButton btn = new JButton(label);
        btn.putClientProperty(FlatClientProperties.STYLE,
                "background: $Unbox.pink; foreground: $Unbox.onPink; focusedBackground: $Unbox.pink;"
                        + "hoverBackground: $Unbox.pinkHover; pressedBackground: $Unbox.pinkHover; borderWidth: 0");
        btn.setFont(bold(13));
        return btn;
    }

    public static JButton secondaryButton(String label) {
        return new JButton(label);
    }
}
