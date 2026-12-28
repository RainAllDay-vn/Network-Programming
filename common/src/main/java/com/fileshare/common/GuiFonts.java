package com.fileshare.common;

import javax.swing.JTable;
import javax.swing.UIManager;
import javax.swing.plaf.FontUIResource;
import java.awt.Dimension;
import java.awt.Font;
import java.util.ArrayList;

/**
 * Enlarges the text of both Swing GUIs so it stays readable on a projector.
 *
 * <p>The factor defaults to {@value #DEFAULT_SCALE} and can be changed with the JVM property
 * {@code -Dfileshare.gui.fontScale=1.8} ({@code 1} keeps the standard Swing size).
 */
public final class GuiFonts {

    public static final String SCALE_PROPERTY = "fileshare.gui.fontScale";
    public static final float DEFAULT_SCALE = 1.5f;
    private static final float MIN_SCALE = 1f;
    private static final float MAX_SCALE = 3f;
    private static final int ROW_PADDING = 4;

    private static boolean applied;

    private GuiFonts() {
    }

    /** Scales all Swing default fonts once; call on the EDT before creating any component. */
    public static synchronized void apply() {
        if (applied) {
            return;
        }
        applied = true;
        float scale = scale();
        for (Object key : new ArrayList<>(UIManager.getLookAndFeelDefaults().keySet())) {
            Font font = UIManager.getFont(key);
            if (font != null) {
                UIManager.put(key, new FontUIResource(font.deriveFont(font.getSize2D() * scale)));
            }
        }
    }

    /** Swing keeps table rows 16 px high whatever the font, so size them to the text. */
    public static void fitRowHeight(JTable table) {
        table.setRowHeight(table.getFontMetrics(table.getFont()).getHeight() + ROW_PADDING);
    }

    public static Font scaled(Font font) {
        return font.deriveFont(font.getSize2D() * scale());
    }

    public static Dimension scaled(Dimension size) {
        return new Dimension(Math.round(size.width * scale()), Math.round(size.height * scale()));
    }

    static float scale() {
        return parseScale(System.getProperty(SCALE_PROPERTY));
    }

    static float parseScale(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_SCALE;
        }
        try {
            float value = Float.parseFloat(raw.trim());
            return Float.isNaN(value) ? DEFAULT_SCALE : Math.min(MAX_SCALE, Math.max(MIN_SCALE, value));
        } catch (NumberFormatException e) {
            return DEFAULT_SCALE;
        }
    }
}
