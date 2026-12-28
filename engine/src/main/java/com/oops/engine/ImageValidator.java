package com.oops.engine;
import java.io.*;
public final class ImageValidator {
  /** Returns the extension of a structurally complete image, or null. */
  public static String type(File f) {
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      long n = r.length(); if (n < 64) return null;
      byte[] h = new byte[12]; r.readFully(h);
      byte[] t = new byte[(int) Math.min(n, 2048)]; r.seek(n - t.length); r.readFully(t);
      String a = new String(h, "ISO-8859-1"), z = new String(t, "ISO-8859-1");
      if (a.startsWith("\u00ff\u00d8") && z.contains("\u00ff\u00d9")) return "jpg";
      if (a.startsWith("\u0089PNG") && z.contains("IEND")) return "png";
      long size = (h[4]&255) | (h[5]&255)<<8 | (h[6]&255)<<16 | (long)(h[7]&255)<<24;
      if (a.startsWith("RIFF") && a.endsWith("WEBP") && n >= size + 8) return "webp";
      return null;
    } catch (IOException e) { return null; }
  }
}
