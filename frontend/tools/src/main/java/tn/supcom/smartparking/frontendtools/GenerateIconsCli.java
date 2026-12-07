package tn.supcom.smartparking.frontendtools;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Génère les icônes des deux applications (lettre P sur fond teal), remplace generate_icons.py
 * (exigence de l'encadrant : plus de Python non-IA dans le projet). Bibliothèque standard du JDK
 * uniquement (java.awt, javax.imageio), pas besoin de Pillow.
 *
 * Usage (depuis frontend/tools) :
 *   mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.GenerateIconsCli
 */
public final class GenerateIconsCli {

    private static final Color BACKGROUND = new Color(11, 93, 93);
    private static final Color WHITE = Color.WHITE;

    private GenerateIconsCli() {
    }

    public static void main(String[] args) throws IOException {
        System.setProperty("java.awt.headless", "true");
        Path folder = Path.of("..", "shared", "icons").toAbsolutePath().normalize();

        // Icônes "any" : coins arrondis. Icône maskable : plein cadre, le système applique son masque.
        writeIcon(icon(192, 0.18, 0.22), folder.resolve("icon-192.png"));
        writeIcon(icon(512, 0.18, 0.22), folder.resolve("icon-512.png"));
        writeIcon(icon(512, 0.28, 0), folder.resolve("icon-maskable-512.png"));
        System.out.println("Icônes générées dans " + folder);
    }

    /** margin : part du côté laissée vide autour du P (zone de sécurité des icônes maskable). */
    private static BufferedImage icon(int size, double margin, double radius) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(BACKGROUND);
        g.fill(new RoundRectangle2D.Double(0, 0, size, size, size * radius, size * radius));

        String letter = "P";
        float fontSize = (float) (size * (1 - 2 * margin) * 0.95);
        Font f = new Font(Font.SANS_SERIF, Font.BOLD, 1).deriveFont(fontSize);
        g.setFont(f);
        g.setColor(WHITE);
        FontMetrics fm = g.getFontMetrics();
        int textWidth = fm.stringWidth(letter);
        int x = (size - textWidth) / 2;
        int y = (size - fm.getHeight()) / 2 + fm.getAscent();
        g.drawString(letter, x, y);
        g.dispose();
        return img;
    }

    private static void writeIcon(BufferedImage img, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        ImageIO.write(img, "png", target.toFile());
    }
}
