package dev.openrail;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Stroke;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Renders a {@link RailTopology.Layout} into a high-contrast schematic transit map {@link BufferedImage}
 * of size {@code (cols * 128) x (rows * 128)} using the embedded Noto Sans CJK SC font subset.
 */
public final class RailMapWallRenderer {

    static final String FONT_RESOURCE = "/fonts/NotoSansSC-Subset.otf";
    static final String TITLE_TEXT = "铁路线路图";

    private static final Color BG_COLOR = new Color(0xF6, 0xF3, 0xEA);
    private static final Color HEADER_BG = new Color(0xE9, 0xE3, 0xD3);
    private static final Color BORDER_COLOR = new Color(0xB8, 0xAF, 0x9B);
    private static final Color TITLE_COLOR = new Color(0x1D, 0x24, 0x2E);
    private static final Color TEXT_COLOR = new Color(0x1E, 0x22, 0x29);
    private static final Color HALO_COLOR = new Color(0xF6, 0xF3, 0xEA, 235);
    private static final Color NETHER_RED = new Color(0xD6, 0x28, 0x28);
    private static final Color BREAK_RED = new Color(0xCC, 0x1F, 0x1F);
    private static final Color TRANSFER_RING = new Color(0x1E, 0x29, 0x3B);

    private static final Color[] LINE_PALETTE = {
        new Color(0x1D, 0x6F, 0xD6), // trunk blue
        new Color(0x2A, 0x9D, 0x5C), // branch green
        new Color(0xE0, 0x7A, 0x22), // branch orange
        new Color(0x8E, 0x44, 0xAD), // branch purple
        new Color(0x00, 0x89, 0x7B), // branch teal
        new Color(0xC2, 0x18, 0x5B), // branch magenta
        new Color(0x5C, 0x6B, 0xC0), // branch indigo
    };

    private static volatile Font cachedBaseFont;

    private RailMapWallRenderer() {
    }

    /** Loads and caches the embedded Noto Sans CJK SC font (independent of host OS fonts). */
    public static Font baseFont(Logger log) {
        Font f = cachedBaseFont;
        if (f != null) {
            return f;
        }
        synchronized (RailMapWallRenderer.class) {
            if (cachedBaseFont != null) {
                return cachedBaseFont;
            }
            try (InputStream in = RailMapWallRenderer.class.getResourceAsStream(FONT_RESOURCE)) {
                if (in != null) {
                    cachedBaseFont = Font.createFont(Font.TRUETYPE_FONT, in);
                    return cachedBaseFont;
                }
                if (log != null) {
                    log.warning("Embedded font resource missing: " + FONT_RESOURCE + "; falling back to SansSerif.");
                }
            } catch (FontFormatException | IOException e) {
                if (log != null) {
                    log.log(Level.WARNING, "Failed to load embedded font " + FONT_RESOURCE, e);
                }
            }
            cachedBaseFont = new Font(Font.SANS_SERIF, Font.PLAIN, 12);
            return cachedBaseFont;
        }
    }

    /** Renders the full map wall image of dimensions {@code (cols * 128) x (rows * 128)}. */
    public static BufferedImage render(RailTopology.Layout layout, int cols, int rows, Logger log) {
        int width = Math.max(1, cols) * RailTopology.TILE_SIZE;
        int height = Math.max(1, rows) * RailTopology.TILE_SIZE;
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            configureHints(g);
            Font base = baseFont(log);

            // Background & outer frame.
            g.setColor(BG_COLOR);
            g.fillRect(0, 0, width, height);

            int headerH = Math.max(24, Math.min(40, (int) Math.round(height * 0.11)));
            g.setColor(HEADER_BG);
            g.fillRect(0, 0, width, headerH);
            g.setColor(BORDER_COLOR);
            g.setStroke(new BasicStroke(1.5f));
            g.drawLine(0, headerH, width, headerH);
            g.drawRect(1, 1, width - 3, height - 3);

            // Title "铁路线路图".
            float titleSize = Math.max(12f, Math.min(22f, headerH * 0.56f));
            Font titleFont = base.deriveFont(Font.BOLD, titleSize);
            g.setFont(titleFont);
            FontMetrics titleFm = g.getFontMetrics();
            int titleW = titleFm.stringWidth(TITLE_TEXT);
            int titleX = Math.max(6, (width - titleW) / 2);
            int titleY = (headerH - titleFm.getHeight()) / 2 + titleFm.getAscent();
            g.setColor(TITLE_COLOR);
            g.drawString(TITLE_TEXT, titleX, titleY);

            if (layout == null || layout.nodes().isEmpty()) {
                drawCenteredMessage(g, base, "暂无已登记站点", width, headerH, height - headerH);
                return img;
            }

            boolean drawLegend = height >= 256 && width >= 256;
            int legendH = drawLegend ? 22 : 0;

            int padX = Math.max(24, Math.min(56, width / 8));
            int padTop = Math.max(22, Math.min(42, (height - headerH) / 9));
            int padBottom = Math.max(22, Math.min(42, (height - headerH) / 9)) + legendH;

            double drawLeft = padX;
            double drawRight = Math.max(drawLeft + 10, width - padX);
            double drawTop = headerH + padTop;
            double drawBottom = Math.max(drawTop + 10, height - padBottom);

            // Compute pixel coordinates for every station node.
            Map<String, double[]> nodeXY = new HashMap<>();
            int gw = layout.gridWidthUnits();
            int gh = layout.gridHeightUnits();
            double stepX = gw > 0 ? (drawRight - drawLeft) / gw : 0;
            double stepY = gh > 0 ? (drawBottom - drawTop) / gh : 0;
            double centerX = (drawLeft + drawRight) / 2.0;
            double centerY = (drawTop + drawBottom) / 2.0;

            for (RailTopology.LayoutNode node : layout.nodes()) {
                double px = gw > 0 ? drawLeft + node.gridX() * stepX : centerX;
                double py = gh > 0 ? drawTop + node.gridY() * stepY : centerY;
                nodeXY.put(node.key(), new double[] {px, py});
            }

            double minStep = Math.min(gw > 0 ? stepX : (drawRight - drawLeft),
                gh > 0 ? stepY : (drawBottom - drawTop));
            float lineWidth = (float) Math.max(2.5, Math.min(5.5, minStep * 0.08));
            double stationRadius = Math.max(4.0, Math.min(7.5, minStep * 0.11));
            float labelFontSize = (float) Math.max(9.0, Math.min(14.0, minStep * 0.22));
            float breakFontSize = Math.max(8.5f, labelFontSize * 0.85f);

            // Track pairs that have a surface edge so parallel Nether edges offset cleanly.
            Set<String> surfacePairs = new HashSet<>();
            for (RailTopology.LayoutEdge e : layout.edges()) {
                if (!e.netherSegment()) {
                    surfacePairs.add(pairKey(e.keyA(), e.keyB()));
                }
            }

            // 1. Draw surface edges first, then Nether dashed edges on top.
            for (RailTopology.LayoutEdge edge : layout.edges()) {
                if (!edge.netherSegment()) {
                    drawEdge(g, layout, edge, nodeXY, lineWidth, breakFontSize, base, false);
                }
            }
            for (RailTopology.LayoutEdge edge : layout.edges()) {
                if (edge.netherSegment()) {
                    boolean parallel = surfacePairs.contains(pairKey(edge.keyA(), edge.keyB()));
                    drawEdge(g, layout, edge, nodeXY, lineWidth, breakFontSize, base, parallel);
                }
            }

            // 2. Draw station dots / double concentric transfer circles.
            for (RailTopology.LayoutNode node : layout.nodes()) {
                double[] p = nodeXY.get(node.key());
                if (p != null) {
                    drawStationMarker(g, node, p[0], p[1], stationRadius);
                }
            }

            // 3. Draw station name labels with halo for legibility.
            Font labelFont = base.deriveFont(Font.PLAIN, labelFontSize);
            g.setFont(labelFont);
            for (RailTopology.LayoutNode node : layout.nodes()) {
                double[] p = nodeXY.get(node.key());
                if (p != null) {
                    drawStationLabel(g, layout.mainAxis(), node, p[0], p[1], stationRadius, width, height, headerH, legendH);
                }
            }

            // 4. Optional compact legend at the bottom.
            if (drawLegend) {
                drawLegend(g, base, width, height, legendH);
            }
        } finally {
            g.dispose();
        }
        return img;
    }

    /** Extracts a single 128x128 tile slice (0-based column and row). */
    public static BufferedImage sliceTile(BufferedImage full, int colZeroBased, int rowZeroBased) {
        int x = colZeroBased * RailTopology.TILE_SIZE;
        int y = rowZeroBased * RailTopology.TILE_SIZE;
        BufferedImage tile = new BufferedImage(RailTopology.TILE_SIZE, RailTopology.TILE_SIZE, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = tile.createGraphics();
        try {
            g.drawImage(full, 0, 0, RailTopology.TILE_SIZE, RailTopology.TILE_SIZE,
                x, y, x + RailTopology.TILE_SIZE, y + RailTopology.TILE_SIZE, null);
        } finally {
            g.dispose();
        }
        return tile;
    }

    private static void drawEdge(Graphics2D g, RailTopology.Layout layout, RailTopology.LayoutEdge edge,
                                 Map<String, double[]> nodeXY, float lineWidth, float breakFontSize,
                                 Font baseFont, boolean parallelNetherOffset) {
        double[] pa = nodeXY.get(edge.keyA());
        double[] pb = nodeXY.get(edge.keyB());
        if (pa == null || pb == null) {
            return;
        }
        double x1 = pa[0], y1 = pa[1];
        double x2 = pb[0], y2 = pb[1];

        Color color = edge.netherSegment() ? NETHER_RED : paletteColor(edge.lineIndex());
        Stroke stroke = edge.netherSegment()
            ? new BasicStroke(Math.max(2.2f, lineWidth * 0.85f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND,
                10f, new float[] {8f, 5f}, 0f)
            : new BasicStroke(edge.onTrunk() ? lineWidth * 1.15f : lineWidth,
                BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);

        g.setColor(color);
        g.setStroke(stroke);

        double mx, my, segDx, segDy;

        if (parallelNetherOffset) {
            // Offset parallel Nether Express line slightly to the side so both surface & Nether lines are visible.
            double dx = x2 - x1;
            double dy = y2 - y1;
            double len = Math.hypot(dx, dy);
            double off = Math.max(8.0, lineWidth * 2.2);
            double nx = len > 1e-3 ? -dy / len * off : off;
            double ny = len > 1e-3 ? dx / len * off : 0;
            double ox1 = x1 + nx, oy1 = y1 + ny;
            double ox2 = x2 + nx, oy2 = y2 + ny;
            g.draw(new Line2D.Double(x1, y1, ox1, oy1));
            g.draw(new Line2D.Double(ox1, oy1, ox2, oy2));
            g.draw(new Line2D.Double(ox2, oy2, x2, y2));
            mx = (ox1 + ox2) / 2.0;
            my = (oy1 + oy2) / 2.0;
            segDx = ox2 - ox1;
            segDy = oy2 - oy1;
        } else if (Math.abs(x1 - x2) > 1.0 && Math.abs(y1 - y2) > 1.0) {
            // Clean orthogonal metro L-elbow when connecting trunk to offset branch.
            double elbowX, elbowY;
            if (layout.mainAxis() == RailTopology.MainAxis.NORTH_SOUTH) {
                elbowX = x1;
                elbowY = y2;
            } else {
                elbowX = x2;
                elbowY = y1;
            }
            g.draw(new Line2D.Double(x1, y1, elbowX, elbowY));
            g.draw(new Line2D.Double(elbowX, elbowY, x2, y2));
            double d1 = Math.hypot(elbowX - x1, elbowY - y1);
            double d2 = Math.hypot(x2 - elbowX, y2 - elbowY);
            if (d1 >= d2) {
                mx = (x1 + elbowX) / 2.0;
                my = (y1 + elbowY) / 2.0;
                segDx = elbowX - x1;
                segDy = elbowY - y1;
            } else {
                mx = (elbowX + x2) / 2.0;
                my = (elbowY + y2) / 2.0;
                segDx = x2 - elbowX;
                segDy = y2 - elbowY;
            }
        } else {
            g.draw(new Line2D.Double(x1, y1, x2, y2));
            mx = (x1 + x2) / 2.0;
            my = (y1 + y2) / 2.0;
            segDx = x2 - x1;
            segDy = y2 - y1;
        }

        if (edge.broken()) {
            drawBreakSymbolAndLabel(g, mx, my, segDx, segDy, lineWidth, edge.breakLabel(), baseFont, breakFontSize);
        }
    }

    private static void drawBreakSymbolAndLabel(Graphics2D g, double mx, double my, double dx, double dy,
                                                float lineWidth, String label, Font baseFont, float fontSize) {
        double len = Math.hypot(dx, dy);
        double ux = len > 1e-3 ? dx / len : 1.0;
        double uy = len > 1e-3 ? dy / len : 0.0;
        // Normal perpendicular to the segment.
        double nx = -uy;
        double ny = ux;

        // Clear a small gap on the line behind the double-slash symbol.
        double gapHalf = Math.max(5.5, lineWidth * 1.3);
        g.setColor(BG_COLOR);
        g.setStroke(new BasicStroke(lineWidth + 4f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL));
        g.draw(new Line2D.Double(mx - ux * gapHalf, my - uy * gapHalf, mx + ux * gapHalf, my + uy * gapHalf));

        // Draw two parallel red slanted slash bars across the break.
        double slashHalf = Math.max(6.0, lineWidth * 1.55);
        double slashSpacing = Math.max(3.5, lineWidth * 0.85);
        double tilt = 0.45; // slant factor along line axis
        g.setColor(BREAK_RED);
        g.setStroke(new BasicStroke(Math.max(2.0f, lineWidth * 0.55f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        for (int s : new int[] {-1, 1}) {
            double cx = mx + ux * (s * slashSpacing * 0.65);
            double cy = my + uy * (s * slashSpacing * 0.65);
            double ax = cx + (nx - ux * tilt) * slashHalf;
            double ay = cy + (ny - uy * tilt) * slashHalf;
            double bx = cx - (nx - ux * tilt) * slashHalf;
            double by = cy - (ny - uy * tilt) * slashHalf;
            g.draw(new Line2D.Double(ax, ay, bx, by));
        }

        // Draw "约 N 格" label beside the break symbol.
        Font f = baseFont.deriveFont(Font.BOLD, fontSize);
        g.setFont(f);
        FontMetrics fm = g.getFontMetrics();
        int tw = fm.stringWidth(label);
        double labelOffset = slashHalf + 5.0;
        int tx, ty;
        if (Math.abs(uy) >= Math.abs(ux)) {
            // Mostly vertical segment -> place label to the right.
            tx = (int) Math.round(mx + labelOffset);
            ty = (int) Math.round(my + fm.getAscent() * 0.35);
        } else {
            // Mostly horizontal segment -> place label above.
            tx = (int) Math.round(mx - tw / 2.0);
            ty = (int) Math.round(my - labelOffset);
        }
        drawTextWithHalo(g, label, tx, ty, BREAK_RED);
    }

    private static void drawStationMarker(Graphics2D g, RailTopology.LayoutNode node, double x, double y, double r) {
        Color ringColor = node.onTrunk() ? LINE_PALETTE[0] : paletteColor(node.branchIndex());
        if (node.transfer()) {
            // Double concentric circles for transfer hubs.
            double outerR = r * 1.45;
            double innerR = r * 0.72;
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(x - outerR, y - outerR, outerR * 2, outerR * 2));
            g.setColor(TRANSFER_RING);
            g.setStroke(new BasicStroke(2.2f));
            g.draw(new Ellipse2D.Double(x - outerR, y - outerR, outerR * 2, outerR * 2));

            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(x - innerR, y - innerR, innerR * 2, innerR * 2));
            g.setColor(ringColor);
            g.setStroke(new BasicStroke(2.0f));
            g.draw(new Ellipse2D.Double(x - innerR, y - innerR, innerR * 2, innerR * 2));
        } else {
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(x - r, y - r, r * 2, r * 2));
            g.setColor(ringColor);
            g.setStroke(new BasicStroke(2.2f));
            g.draw(new Ellipse2D.Double(x - r, y - r, r * 2, r * 2));
        }
    }

    private static void drawStationLabel(Graphics2D g, RailTopology.MainAxis axis, RailTopology.LayoutNode node,
                                         double x, double y, double radius,
                                         int canvasW, int canvasH, int headerH, int legendH) {
        String name = node.name();
        FontMetrics fm = g.getFontMetrics();
        int tw = fm.stringWidth(name);
        int th = fm.getHeight();
        double markerR = node.transfer() ? radius * 1.55 : radius * 1.15;

        int tx, ty;
        if (axis == RailTopology.MainAxis.NORTH_SOUTH) {
            if (node.onTrunk()) {
                // Vertical trunk: place name to the clear side (right if hint >= 0, else left).
                if (node.labelSideHint() >= 0) {
                    tx = (int) Math.round(x + markerR + 4);
                } else {
                    tx = (int) Math.round(x - markerR - 4 - tw);
                }
                ty = (int) Math.round(y + fm.getAscent() * 0.35);
            } else {
                // Horizontal branch: place name centered above the station dot.
                tx = (int) Math.round(x - tw / 2.0);
                ty = (int) Math.round(y - markerR - 4);
            }
        } else {
            if (node.onTrunk()) {
                // Horizontal trunk: place name centered below or above (avoiding branch side).
                tx = (int) Math.round(x - tw / 2.0);
                if (node.labelSideHint() >= 0) {
                    ty = (int) Math.round(y + markerR + fm.getAscent() + 2);
                } else {
                    ty = (int) Math.round(y - markerR - 4);
                }
            } else {
                // Vertical branch: place name to the right.
                tx = (int) Math.round(x + markerR + 4);
                ty = (int) Math.round(y + fm.getAscent() * 0.35);
            }
        }

        // Clamp inside drawable bounds so labels never clip off canvas edges.
        tx = Math.max(4, Math.min(canvasW - tw - 4, tx));
        int minY = headerH + fm.getAscent() + 3;
        int maxY = canvasH - legendH - Math.max(4, fm.getDescent() + 2);
        ty = Math.max(minY, Math.min(maxY, ty));

        drawTextWithHalo(g, name, tx, ty, TEXT_COLOR);
    }

    private static void drawTextWithHalo(Graphics2D g, String text, int x, int y, Color fg) {
        g.setColor(HALO_COLOR);
        g.drawString(text, x - 1, y);
        g.drawString(text, x + 1, y);
        g.drawString(text, x, y - 1);
        g.drawString(text, x, y + 1);
        g.setColor(fg);
        g.drawString(text, x, y);
    }

    private static void drawLegend(Graphics2D g, Font baseFont, int width, int height, int legendH) {
        int yTop = height - legendH;
        g.setColor(HEADER_BG);
        g.fillRect(2, yTop, width - 4, legendH - 2);
        g.setColor(BORDER_COLOR);
        g.setStroke(new BasicStroke(1f));
        g.drawLine(2, yTop, width - 3, yTop);

        Font f = baseFont.deriveFont(Font.PLAIN, 9.5f);
        g.setFont(f);
        FontMetrics fm = g.getFontMetrics();
        int cy = yTop + legendH / 2;
        int ty = cy + fm.getAscent() / 2 - 1;
        int x = 8;

        // 1. Overworld rail
        g.setColor(LINE_PALETTE[0]);
        g.setStroke(new BasicStroke(2.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawLine(x, cy, x + 14, cy);
        x += 18;
        g.setColor(TEXT_COLOR);
        g.drawString("主世界", x, ty);
        x += fm.stringWidth("主世界") + 10;

        // 2. Nether express
        g.setColor(NETHER_RED);
        g.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f, new float[] {4f, 3f}, 0f));
        g.drawLine(x, cy, x + 16, cy);
        x += 20;
        g.setColor(TEXT_COLOR);
        g.drawString("地狱段", x, ty);
        x += fm.stringWidth("地狱段") + 10;

        // 3. Transfer double circle
        if (x + 55 < width) {
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(x, cy - 4.5, 9, 9));
            g.setColor(TRANSFER_RING);
            g.setStroke(new BasicStroke(1.3f));
            g.draw(new Ellipse2D.Double(x, cy - 4.5, 9, 9));
            g.setColor(LINE_PALETTE[0]);
            g.draw(new Ellipse2D.Double(x + 2.2, cy - 2.3, 4.6, 4.6));
            x += 13;
            g.setColor(TEXT_COLOR);
            g.drawString("换乘", x, ty);
            x += fm.stringWidth("换乘") + 10;
        }

        // 4. Break symbol
        if (x + 65 < width) {
            g.setColor(BREAK_RED);
            g.setStroke(new BasicStroke(1.6f));
            g.drawLine(x + 2, cy + 4, x + 6, cy - 4);
            g.drawLine(x + 6, cy + 4, x + 10, cy - 4);
            x += 14;
            g.setColor(TEXT_COLOR);
            g.drawString("长段省略", x, ty);
        }
    }

    private static void drawCenteredMessage(Graphics2D g, Font baseFont, String msg, int width, int top, int availH) {
        Font f = baseFont.deriveFont(Font.PLAIN, 14f);
        g.setFont(f);
        FontMetrics fm = g.getFontMetrics();
        int x = Math.max(8, (width - fm.stringWidth(msg)) / 2);
        int y = top + (availH - fm.getHeight()) / 2 + fm.getAscent();
        g.setColor(TEXT_COLOR);
        g.drawString(msg, x, y);
    }

    private static Color paletteColor(int idx) {
        int i = Math.floorMod(idx, LINE_PALETTE.length);
        return LINE_PALETTE[i];
    }

    private static String pairKey(String a, String b) {
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }

    private static void configureHints(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
    }
}
