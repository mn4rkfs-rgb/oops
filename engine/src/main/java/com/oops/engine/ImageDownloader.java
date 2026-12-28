package com.oops.engine;
import java.io.*; import java.net.*; import java.nio.file.*; import java.util.*;
public final class ImageDownloader {
  public interface Job { boolean cancelled(); void page(int done, int total); Map<String,String> headers(String url); boolean decodes(File f); default void stage(String s){} }
  public static File chapter(File root, String id, List<String> urls, Job job) throws IOException {
    File done = new File(root, id), tmp = new File(root, id + ".tmp");
    if (done.exists()) {
      job.stage("verifying");
      if (verified(done, job)) return done;
      new File(done, "pages.txt").delete(); new File(done, "manifest.json").delete();
      if (tmp.exists() || !done.renameTo(tmp)) throw new IOException("storage");
    }
    if (urls.isEmpty()) throw new IOException("no_pages");
    if (!tmp.isDirectory() && !tmp.mkdirs()) throw new IOException("storage");
    List<String> names = new ArrayList<>();
    for (String url : urls) {
      String stem = String.format(Locale.ROOT, "%04d-%08x", names.size() + 1, url.hashCode());
      String name = null;
      for (String x : new String[]{"jpg","png","webp"}) if (x.equals(ImageValidator.type(new File(tmp, stem + "." + x)))) name = stem + "." + x;
      if (name == null) name = one(url, tmp, stem, job);
      names.add(name); job.page(names.size(), urls.size());
    }
    job.stage("verifying");
    for (String n : names) if (!good(new File(tmp, n), job)) throw new IOException("verify_failed");
    job.stage("saving");
    Files.write(new File(tmp, "pages.txt").toPath(), names);
    Files.move(tmp.toPath(), done.toPath());
    return done;
  }
  static boolean good(File f, Job job) { return ImageValidator.type(f) != null && job.decodes(f); }
  public static boolean verified(File dir, Job job) {
    try {
      List<String> names = Files.readAllLines(new File(dir, "pages.txt").toPath());
      for (String n : names) if (!good(new File(dir, n), job)) return false;
      return !names.isEmpty();
    } catch (IOException e) { return false; }
  }
  private static String one(String url, File dir, String stem, Job job) throws IOException {
    File part = new File(dir, stem + ".part"); String why = ""; int page = Integer.parseInt(stem.substring(0, 4));
    HttpFailure last = null;
    for (int attempt = 0; attempt < 3; attempt++) {
      if (job.cancelled()) throw new IOException("cancelled");
      HttpURLConnection c = null;
      try {
        c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(20000);
        job.headers(url).forEach(c::setRequestProperty);
        int code = c.getResponseCode();
        if (code != 200) {
          HttpFailure f = new HttpFailure(c.getHeaderField("cf-mitigated") != null ? "cloudflare" : "http_" + code, code, url, "image", page);
          if (code != 429 && code < 500) throw f;
          why = f.getMessage(); last = f;
          throw new IOException(why);
        }
        long expected = c.getContentLengthLong(), n = 0;
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
          byte[] b = new byte[32768];
          for (int r; (r = in.read(b)) != -1; n += r) { if (job.cancelled()) throw new IOException("cancelled"); out.write(b, 0, r); }
        }
        String ext = ImageValidator.type(part);
        if ((expected >= 0 && n != expected) || ext == null || !job.decodes(part)) throw new IOException("bad_image");
        Files.move(part.toPath(), new File(dir, stem + "." + ext).toPath(), StandardCopyOption.REPLACE_EXISTING);
        return stem + "." + ext;
      } catch (HttpFailure e) { part.delete(); if (e.code != 429 && e.code < 500) throw e; }
      catch (IOException e) { why = String.valueOf(e.getMessage()); part.delete(); }
      finally { if (c != null) c.disconnect(); }
      try { Thread.sleep(400L << attempt); } catch (InterruptedException e) { throw new IOException("cancelled"); }
    }
    if (last != null && !job.cancelled()) throw last;
    throw new IOException(job.cancelled() ? "cancelled" : "download_failed:" + why);
  }
}
