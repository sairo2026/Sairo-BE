package com.sairo.be.demo.storage;

import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;

public final class DemoPhotoFactory {

  private static final int WIDTH = 640;
  private static final int HEIGHT = 420;

  private DemoPhotoFactory() {}

  public static byte[] png(String seed) {
    CRC32 crc = new CRC32();
    crc.update(seed.getBytes(StandardCharsets.UTF_8));
    long hash = crc.getValue();
    float hue = (hash % 360) / 360f;
    Color sky = Color.getHSBColor(hue, 0.25f, 0.95f);
    Color ground = Color.getHSBColor(hue, 0.35f, 0.70f);
    Color wall = Color.getHSBColor((hue + 0.08f) % 1f, 0.15f, 0.98f);
    Color roof = Color.getHSBColor((hue + 0.5f) % 1f, 0.45f, 0.55f);

    BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = image.createGraphics();
    try {
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.setPaint(new GradientPaint(0, 0, sky, 0, HEIGHT * 0.7f, Color.WHITE));
      g.fillRect(0, 0, WIDTH, HEIGHT);
      g.setColor(ground);
      g.fillRect(0, (int) (HEIGHT * 0.72), WIDTH, HEIGHT);

      int floors = 3 + (int) (hash % 5);
      int buildingWidth = 220;
      int floorHeight = 34;
      int left = 120 + (int) ((hash >> 8) % 120);
      int bottom = (int) (HEIGHT * 0.74);
      int top = bottom - floors * floorHeight;
      g.setColor(wall);
      g.fillRect(left, top, buildingWidth, floors * floorHeight);
      g.setColor(roof);
      g.fillPolygon(
          new Polygon(
              new int[] {left - 12, left + buildingWidth / 2, left + buildingWidth + 12},
              new int[] {top, top - 40, top},
              3));
      g.setColor(roof.darker());
      for (int floor = 0; floor < floors; floor++) {
        for (int column = 0; column < 5; column++) {
          g.fillRect(left + 16 + column * 42, top + 8 + floor * floorHeight, 24, 18);
        }
      }
    } finally {
      g.dispose();
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      ImageIO.write(image, "png", out);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }
}
