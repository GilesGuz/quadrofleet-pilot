package com.quadrofleet.sim;

import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Draws a very simple FPV view from the simulated aircraft: sky, ground with a 10 m grid, a landing
 * pad at the start point, and flat-shaded boxes for trees, houses and poles. Software rendering with
 * Java2D (painter's algorithm, near-plane clipping, distance haze), into a BGR image whose bytes go
 * straight to GStreamer.
 */
final class SceneRenderer {

    private static final double NEAR = 0.15;
    private static final double HFOV_DEG = 100;
    private static final double CAMERA_TILT_DEG = 15;
    private static final double CAMERA_HEIGHT_M = 0.12;
    private static final double DRAW_DISTANCE_M = 900;
    private static final double GRID_STEP_M = 10;
    private static final double GRID_EXTENT_M = 250;

    private static final Color SKY_TOP = new Color(58, 112, 190);
    private static final Color SKY_HORIZON = new Color(196, 214, 232);
    private static final Color HAZE = new Color(170, 188, 170);
    private static final Color GROUND = new Color(72, 122, 56);
    private static final double[] SUN = normalize(0.35, -0.45, 0.82);

    private record Box(double e, double n, double halfE, double halfN, double height, Color color) {
    }

    private record Face(double[][] corners, Color color, double distSq) {
    }

    private final int w;
    private final int h;
    private final double focal;
    private final BufferedImage image;
    private final Graphics2D g;
    private final byte[] pixels;
    private final Font hudFont;
    private final List<Box> boxes = new ArrayList<>();

    // camera basis for the current frame (world east/north/up)
    private double cx, cy, cz;
    private final double[] camRight = new double[3];
    private final double[] camUp = new double[3];
    private final double[] camFwd = new double[3];

    SceneRenderer(int width, int height) {
        this.w = width;
        this.h = height;
        this.focal = (w / 2.0) / Math.tan(Math.toRadians(HFOV_DEG / 2));
        this.image = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        this.pixels = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
        this.g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        this.hudFont = new Font(Font.MONOSPACED, Font.BOLD, Math.max(11, h / 30));
        buildWorld();
    }

    /** Fixed, repeatable scenery around the start point. */
    private void buildWorld() {
        Random rnd = new Random(42);
        for (int i = 0; i < 140; i++) {
            double dist = 30 + rnd.nextDouble() * 620;
            double ang = rnd.nextDouble() * Math.PI * 2;
            double e = Math.sin(ang) * dist, n = Math.cos(ang) * dist;
            int kind = rnd.nextInt(10);
            if (kind < 6) {          // tree
                double s = 2 + rnd.nextDouble() * 2;
                boxes.add(new Box(e, n, s, s, 7 + rnd.nextDouble() * 9,
                        new Color(40 + rnd.nextInt(30), 95 + rnd.nextInt(40), 40 + rnd.nextInt(20))));
            } else if (kind < 9) {   // house
                Color[] walls = {new Color(205, 190, 160), new Color(180, 90, 70), new Color(200, 200, 205)};
                boxes.add(new Box(e, n, 4 + rnd.nextDouble() * 4, 4 + rnd.nextDouble() * 5,
                        4 + rnd.nextDouble() * 5, walls[rnd.nextInt(walls.length)]));
            } else {                 // pole / mast
                boxes.add(new Box(e, n, 0.6, 0.6, 20 + rnd.nextDouble() * 20, new Color(200, 60, 50)));
            }
        }
        // a short row of marker poles leading away north from the pad
        for (int i = 1; i <= 6; i++) {
            boxes.add(new Box(-8, i * 25, 0.4, 0.4, 6, new Color(240, 150, 30)));
            boxes.add(new Box(8, i * 25, 0.4, 0.4, 6, new Color(240, 150, 30)));
        }
    }

    /** Renders one frame and returns the image's BGR bytes (the same array every call). */
    byte[] render(FlightModel.Snapshot s, String hudText) {
        setCamera(s);
        drawSkyAndGround();
        drawGrid();
        drawPad();
        drawBoxes();
        drawHud(hudText);
        return pixels;
    }

    private void setCamera(FlightModel.Snapshot s) {
        cx = s.eastM();
        cy = s.northM();
        cz = s.altM() + CAMERA_HEIGHT_M;
        double y = Math.toRadians(s.yawDeg());
        double p = Math.toRadians(s.pitchDeg() + CAMERA_TILT_DEG);   // camera tilted up from the body
        double r = Math.toRadians(s.rollDeg());
        double[] right0 = {Math.cos(y), -Math.sin(y), 0};
        double[] fwd0 = {Math.sin(y), Math.cos(y), 0};
        double cp = Math.cos(p), sp = Math.sin(p), cr = Math.cos(r), sr = Math.sin(r);
        for (int i = 0; i < 3; i++) {
            double up0 = i == 2 ? 1 : 0;
            double fwd1 = fwd0[i] * cp + up0 * sp;        // pitch about right
            double up1 = up0 * cp - fwd0[i] * sp;
            camRight[i] = right0[i] * cr - up1 * sr;      // roll about forward
            camUp[i] = up1 * cr + right0[i] * sr;
            camFwd[i] = fwd1;
        }
    }

    private void drawSkyAndGround() {
        // Horizon: where horizontal directions ahead of the camera land on screen.
        double fx = camFwd[0], fy = camFwd[1];
        double len = Math.hypot(fx, fy);
        if (len < 1e-6) {
            fx = 0;
            fy = 1;
            len = 1;
        }
        fx /= len;
        fy /= len;
        double[] horizon = projectDirection(fx, fy, 0);
        double[] skyUp = projectDirection(fx, fy, 0.9);
        double[] groundDown = projectDirection(fx, fy, -0.35);

        if (horizon != null && skyUp != null) {
            g.setPaint(new GradientPaint((float) horizon[0], (float) horizon[1], SKY_HORIZON,
                    (float) skyUp[0], (float) skyUp[1], SKY_TOP));
        } else {
            g.setPaint(SKY_TOP);
        }
        g.fillRect(0, 0, w, h);

        double r = 4000;
        double[][] quad = {
                {cx - r, cy - r, 0}, {cx + r, cy - r, 0}, {cx + r, cy + r, 0}, {cx - r, cy + r, 0}};
        Path2D ground = polygon(quad);
        if (ground != null) {
            if (horizon != null && groundDown != null) {
                g.setPaint(new GradientPaint((float) horizon[0], (float) horizon[1], HAZE,
                        (float) groundDown[0], (float) groundDown[1], GROUND));
            } else {
                g.setPaint(GROUND);
            }
            g.fill(ground);
        }
    }

    private void drawGrid() {
        double baseE = Math.floor(cx / GRID_STEP_M) * GRID_STEP_M;
        double baseN = Math.floor(cy / GRID_STEP_M) * GRID_STEP_M;
        int lines = (int) (GRID_EXTENT_M / GRID_STEP_M);
        double chunk = 50;                               // segments only for the distance fade: 10 per line
        for (int i = -lines; i <= lines; i++) {
            double e = baseE + i * GRID_STEP_M;
            double n = baseN + i * GRID_STEP_M;
            for (double t = -GRID_EXTENT_M; t < GRID_EXTENT_M; t += chunk) {
                gridSegment(e, baseN + t, e, baseN + t + chunk);
                gridSegment(baseE + t, n, baseE + t + chunk, n);
            }
        }
    }

    private static final Color[] GRID_COLOURS = new Color[111];
    static {
        for (int i = 0; i < GRID_COLOURS.length; i++) GRID_COLOURS[i] = new Color(30, 60, 25, i);
    }
    private final Line2D.Double gridLine = new Line2D.Double();

    private void gridSegment(double e1, double n1, double e2, double n2) {
        double me = (e1 + e2) / 2 - cx, mn = (n1 + n2) / 2 - cy;
        double dist = Math.sqrt(me * me + mn * mn + cz * cz);
        int alpha = (int) Math.round(110 * Math.max(0, 1 - dist / GRID_EXTENT_M));
        if (alpha <= 2) return;
        double[] a = toCamera(e1, n1, 0.01), b = toCamera(e2, n2, 0.01);
        if (a[2] < NEAR && b[2] < NEAR) return;
        if (a[2] < NEAR) a = clipPoint(a, b);
        else if (b[2] < NEAR) b = clipPoint(b, a);
        g.setColor(GRID_COLOURS[Math.min(alpha, GRID_COLOURS.length - 1)]);
        gridLine.setLine(sx(a), sy(a), sx(b), sy(b));
        g.draw(gridLine);
    }

    private void drawPad() {
        fillWorldQuad(-3, -3, 3, 3, 0.02, new Color(60, 60, 64));
        Color mark = new Color(235, 200, 40);
        fillWorldQuad(-1.6, -1.6, -1.0, 1.6, 0.03, mark);
        fillWorldQuad(1.0, -1.6, 1.6, 1.6, 0.03, mark);
        fillWorldQuad(-1.0, -0.3, 1.0, 0.3, 0.03, mark);
    }

    private void fillWorldQuad(double e1, double n1, double e2, double n2, double z, Color c) {
        Path2D p = polygon(new double[][]{{e1, n1, z}, {e2, n1, z}, {e2, n2, z}, {e1, n2, z}});
        if (p != null) {
            g.setColor(c);
            g.fill(p);
        }
    }

    private void drawBoxes() {
        List<Face> faces = new ArrayList<>();
        for (Box b : boxes) {
            double de = b.e() - cx, dn = b.n() - cy;
            if (de * de + dn * dn > DRAW_DISTANCE_M * DRAW_DISTANCE_M) continue;
            double e0 = b.e() - b.halfE(), e1 = b.e() + b.halfE();
            double n0 = b.n() - b.halfN(), n1 = b.n() + b.halfN();
            double top = b.height();
            addFace(faces, b, new double[][]{{e0, n0, top}, {e1, n0, top}, {e1, n1, top}, {e0, n1, top}}, 0, 0, 1);
            addFace(faces, b, new double[][]{{e1, n0, 0}, {e1, n1, 0}, {e1, n1, top}, {e1, n0, top}}, 1, 0, 0);
            addFace(faces, b, new double[][]{{e0, n1, 0}, {e0, n0, 0}, {e0, n0, top}, {e0, n1, top}}, -1, 0, 0);
            addFace(faces, b, new double[][]{{e1, n1, 0}, {e0, n1, 0}, {e0, n1, top}, {e1, n1, top}}, 0, 1, 0);
            addFace(faces, b, new double[][]{{e0, n0, 0}, {e1, n0, 0}, {e1, n0, top}, {e0, n0, top}}, 0, -1, 0);
        }
        faces.sort((a, b) -> Double.compare(b.distSq(), a.distSq()));
        for (Face f : faces) {
            Path2D p = polygon(f.corners());
            if (p == null) continue;
            g.setColor(f.color());
            g.fill(p);
            g.setColor(f.color().darker());
            g.draw(p);
        }
    }

    private void addFace(List<Face> faces, Box b, double[][] corners, double nx, double ny, double nz) {
        double mx = 0, my = 0, mz = 0;
        for (double[] c : corners) {
            mx += c[0] / 4;
            my += c[1] / 4;
            mz += c[2] / 4;
        }
        double vx = cx - mx, vy = cy - my, vz = cz - mz;
        if (nx * vx + ny * vy + nz * vz <= 0) return;          // facing away
        double distSq = vx * vx + vy * vy + vz * vz;
        double light = 0.45 + 0.55 * Math.max(0, nx * SUN[0] + ny * SUN[1] + nz * SUN[2]);
        double fog = Math.min(0.85, Math.sqrt(distSq) / 1100);
        Color base = b.color();
        Color c = new Color(
                mix(base.getRed() * light, HAZE.getRed(), fog),
                mix(base.getGreen() * light, HAZE.getGreen(), fog),
                mix(base.getBlue() * light, HAZE.getBlue(), fog));
        faces.add(new Face(corners, c, distSq));
    }

    private void drawHud(String text) {
        g.setFont(hudFont);
        int y = h / 2;
        g.setColor(new Color(0, 0, 0, 150));
        g.drawString(text, 9, y + 1);
        g.setColor(Color.WHITE);
        g.drawString(text, 8, y);
    }

    // ---- geometry helpers ----

    private double[] toCamera(double x, double y, double z) {
        double dx = x - cx, dy = y - cy, dz = z - cz;
        return new double[]{
                dx * camRight[0] + dy * camRight[1] + dz * camRight[2],
                dx * camUp[0] + dy * camUp[1] + dz * camUp[2],
                dx * camFwd[0] + dy * camFwd[1] + dz * camFwd[2]};
    }

    /** Screen position of a direction (a point at infinity), or null if it is behind the camera. */
    private double[] projectDirection(double dx, double dy, double dz) {
        double x = dx * camRight[0] + dy * camRight[1] + dz * camRight[2];
        double y = dx * camUp[0] + dy * camUp[1] + dz * camUp[2];
        double z = dx * camFwd[0] + dy * camFwd[1] + dz * camFwd[2];
        if (z < 1e-3) return null;
        return new double[]{w / 2.0 + focal * x / z, h / 2.0 - focal * y / z};
    }

    /** Projects a world polygon after clipping it against the near plane; null if nothing is visible. */
    private Path2D polygon(double[][] world) {
        List<double[]> in = new ArrayList<>(world.length);
        for (double[] p : world) in.add(toCamera(p[0], p[1], p[2]));
        List<double[]> out = new ArrayList<>(in.size() + 2);
        for (int i = 0; i < in.size(); i++) {
            double[] a = in.get(i), b = in.get((i + 1) % in.size());
            boolean aIn = a[2] >= NEAR, bIn = b[2] >= NEAR;
            if (aIn) out.add(a);
            if (aIn != bIn) out.add(clipPoint(aIn ? b : a, aIn ? a : b));
        }
        if (out.size() < 3) return null;
        Path2D.Double path = new Path2D.Double();
        for (int i = 0; i < out.size(); i++) {
            double[] p = out.get(i);
            if (i == 0) path.moveTo(sx(p), sy(p));
            else path.lineTo(sx(p), sy(p));
        }
        path.closePath();
        return path;
    }

    /** Point on segment (behind -> front) where it crosses the near plane. */
    private static double[] clipPoint(double[] behind, double[] front) {
        double t = (NEAR - behind[2]) / (front[2] - behind[2]);
        return new double[]{
                behind[0] + (front[0] - behind[0]) * t,
                behind[1] + (front[1] - behind[1]) * t,
                NEAR};
    }

    private double sx(double[] p) {
        return w / 2.0 + focal * p[0] / p[2];
    }

    private double sy(double[] p) {
        return h / 2.0 - focal * p[1] / p[2];
    }

    private static int mix(double a, double b, double t) {
        return (int) Math.max(0, Math.min(255, Math.round(a * (1 - t) + b * t)));
    }

    private static double[] normalize(double x, double y, double z) {
        double l = Math.sqrt(x * x + y * y + z * z);
        return new double[]{x / l, y / l, z / l};
    }
}
