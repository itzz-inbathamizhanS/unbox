package dev.unbox.desktop.theme;

import com.formdev.flatlaf.FlatDarkLaf;
import com.formdev.flatlaf.FlatLightLaf;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.UIManager;
import javax.swing.border.Border;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Font;

/**
 * Centralized UI theme built around the user's Eosine Pink (浅紅) and Neutral Gray (銀鼠) palette.
 */
public final class UnboxTheme {
    // User palette: 浅紅 (Eosine Pink) + 銀鼠 (Neutral Gray)
    public static final Color EOSINE_PINK = Color.decode("#D96B8C");
    public static final Color EOSINE_PINK_DARK = Color.decode("#C25577");
    public static final Color EOSINE_PINK_SOFT = Color.decode("#F8E8ED");
    public static final Color NEUTRAL_GRAY = Color.decode("#B8BFCF");
    public static final Color NEUTRAL_GRAY_DARK = Color.decode("#8C96AA");

    public static final Color LIGHT_BG = Color.decode("#F6F7FA");
    public static final Color LIGHT_CARD = Color.decode("#FFFFFF");
    public static final Color LIGHT_TEXT = Color.decode("#1E222B");
    public static final Color LIGHT_MUTED = Color.decode("#5D6678");

    public static final Color DARK_BG = Color.decode("#171920");
    public static final Color DARK_CARD = Color.decode("#20232C");
    public static final Color DARK_TEXT = Color.decode("#ECEFF5");
    public static final Color DARK_MUTED = Color.decode("#9DA6B8");

    public static final Color SUCCESS_GREEN = Color.decode("#2E9E6B");
    public static final Color WARN_AMBER = Color.decode("#D98A2B");

    private static boolean darkMode = false;

    private UnboxTheme() {
    }

    public static boolean isDarkMode() {
        return darkMode;
    }

    public static void apply(boolean dark) {
        darkMode = dark;
        if (dark) {
            FlatDarkLaf.setup();
        } else {
            FlatLightLaf.setup();
        }
        UIManager.put("Component.accentColor", EOSINE_PINK);
        UIManager.put("Component.focusColor", EOSINE_PINK);
        UIManager.put("ProgressBar.foreground", EOSINE_PINK);
        UIManager.put("ProgressBar.background", dark ? Color.decode("#2D323E") : Color.decode("#E5E9F0"));
        UIManager.put("Button.arc", 10);
        UIManager.put("Component.arc", 10);
        UIManager.put("TextComponent.arc", 10);
        UIManager.put("defaultFont", new Font("Segoe UI", Font.PLAIN, 13));
    }

    public static Color bg() {
        return darkMode ? DARK_BG : LIGHT_BG;
    }

    public static Color card() {
        return darkMode ? DARK_CARD : LIGHT_CARD;
    }

    public static Color text() {
        return darkMode ? DARK_TEXT : LIGHT_TEXT;
    }

    public static Color muted() {
        return darkMode ? DARK_MUTED : LIGHT_MUTED;
    }

    public static Color border() {
        return darkMode ? Color.decode("#343947") : NEUTRAL_GRAY;
    }

    public static Border cardBorder() {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(border(), 1, true),
                BorderFactory.createEmptyBorder(14, 16, 14, 16)
        );
    }

    public static JButton primaryButton(String label) {
        JButton btn = new JButton(label);
        btn.setBackground(EOSINE_PINK);
        btn.setForeground(Color.WHITE);
        btn.setFocusPainted(false);
        btn.setFont(new Font("Segoe UI", Font.BOLD, 13));
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return btn;
    }

    public static JButton secondaryButton(String label) {
        JButton btn = new JButton(label);
        btn.setBackground(darkMode ? Color.decode("#2A2E3A") : Color.decode("#EEF1F6"));
        btn.setForeground(text());
        btn.setFocusPainted(false);
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return btn;
    }

    public static JPanel cardPanel() {
        JPanel p = new JPanel();
        p.setBackground(card());
        p.setBorder(cardBorder());
        return p;
    }
}
