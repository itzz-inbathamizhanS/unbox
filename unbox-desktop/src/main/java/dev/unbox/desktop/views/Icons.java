package dev.unbox.desktop.views;

import dev.unbox.desktop.theme.UnboxTheme;

import javax.swing.Icon;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Small line icons painted on a 16px grid with 1.6px strokes. Colours are read at paint time. */
final class Icons {
    private Icons() {
    }

    private static Icon icon(Supplier<Color> color, Consumer<Graphics2D> painter) {
        return new Icon() {
            @Override
            public void paintIcon(Component c, Graphics g, int x, int y) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
                g2.translate(x, y);
                g2.setColor(color.get());
                g2.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                painter.accept(g2);
                g2.dispose();
            }

            @Override
            public int getIconWidth() {
                return 16;
            }

            @Override
            public int getIconHeight() {
                return 16;
            }
        };
    }

    static Icon sun() {
        return icon(UnboxTheme::text, g -> {
            g.draw(new Ellipse2D.Double(5, 5, 6, 6));
            for (int i = 0; i < 8; i++) {
                double a = i * Math.PI / 4;
                g.draw(new Line2D.Double(8 + Math.cos(a) * 5.4, 8 + Math.sin(a) * 5.4,
                        8 + Math.cos(a) * 7, 8 + Math.sin(a) * 7));
            }
        });
    }

    static Icon moon() {
        return icon(UnboxTheme::text, g -> {
            Area moon = new Area(new Ellipse2D.Double(2, 2, 12, 12));
            moon.subtract(new Area(new Ellipse2D.Double(6.5, -0.5, 10, 10)));
            g.draw(moon);
        });
    }

    static Icon check(Supplier<Color> color) {
        return icon(color, g -> {
            Path2D p = new Path2D.Double();
            p.moveTo(3, 8.5);
            p.lineTo(6.5, 12);
            p.lineTo(13, 4.5);
            g.draw(p);
        });
    }

    static Icon cross(Supplier<Color> color) {
        return icon(color, g -> {
            g.draw(new Line2D.Double(4, 4, 12, 12));
            g.draw(new Line2D.Double(12, 4, 4, 12));
        });
    }

    static Icon warning(Supplier<Color> color) {
        return icon(color, g -> {
            Path2D p = new Path2D.Double();
            p.moveTo(8, 2);
            p.lineTo(15, 14);
            p.lineTo(1, 14);
            p.closePath();
            g.draw(p);
            g.draw(new Line2D.Double(8, 6.5, 8, 9.5));
            g.draw(new Line2D.Double(8, 11.8, 8, 11.9));
        });
    }

    static Icon lock(Supplier<Color> color) {
        return icon(color, g -> {
            g.draw(new RoundRectangle2D.Double(3.5, 7, 9, 7, 2, 2));
            Path2D p = new Path2D.Double();
            p.moveTo(5.5, 7);
            p.lineTo(5.5, 5);
            p.curveTo(5.5, 1.7, 10.5, 1.7, 10.5, 5);
            p.lineTo(10.5, 7);
            g.draw(p);
        });
    }

    static Icon chevron(BooleanSupplier open) {
        return icon(UnboxTheme::muted, g -> {
            Path2D p = new Path2D.Double();
            if (open.getAsBoolean()) {
                p.moveTo(4, 6);
                p.lineTo(8, 10);
                p.lineTo(12, 6);
            } else {
                p.moveTo(6, 4);
                p.lineTo(10, 8);
                p.lineTo(6, 12);
            }
            g.draw(p);
        });
    }
}
