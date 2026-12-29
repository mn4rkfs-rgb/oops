package com.oops.engine;
import java.io.*; import java.net.*; import java.nio.file.*; import java.util.*;
public final class ImageDownloader {
  public interface Response extends Closeable { int code(); String header(String name); long length(); InputStream body() throws IOException; void close(); }
  public interface Job { boolean cancelled(); void page(int done, int total); Map<String,String> headers(String url); boolean decodes(File f); default void stage(String s){}
    default int parallel() { return 4; }
    default Response open(String url, Map<String,String> headers) throws IOException {
      HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
      c.setConnectTimeout(15000); c.setReadTimeout(20000); headers.forEach(c::setRequestProperty);
      int code = c.getResponseCode();
      return new Response() {
        public int code() { return code; }
        public String header(String n) { return c.getHeaderField(n); }
        public long length() { return c.getContentLengthLong(); }
        public InputStream body() throws IOException { return c.getInputStream(); }
        public void close() { c.disconnect(); }
      };
    } }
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
    String[] slots = new String[urls.size()];
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(Math.max(1, Math.min(job.parallel(), 6)));
    var tasks = new java.util.concurrent.ExecutorCompletionService<Void>(pool);
    try {
      for (int i = 0; i < slots.length; i++) {
        int n = i;
        tasks.submit(() -> {
          String url = urls.get(n), stem = String.format(Locale.ROOT, "%04d-%08x", n + 1, url.hashCode());
          for (String x : new String[]{"jpg","png","webp"}) if (good(new File(tmp, stem + "." + x), job) && x.equals(ImageValidator.type(new File(tmp, stem + "." + x)))) slots[n] = stem + "." + x;
          if (slots[n] == null) slots[n] = one(url, tmp, stem, job);
          return null;
        });
      }
      IOException first = null;
      for (int i = 0, ok = 0; i < slots.length; i++) {
        try { tasks.take().get(); job.page(++ok, slots.length); }
        catch (java.util.concurrent.ExecutionException e) {
          IOException f = e.getCause() instanceof IOException ? (IOException) e.getCause() : new IOException(String.valueOf(e.getCause()));
          if (job.cancelled() || (f instanceof HttpFailure && (((HttpFailure) f).code == 401 || ((HttpFailure) f).code == 403))) throw f;
          if (first == null) first = f;
        }
      }
      if (first != null) throw first;
    } catch (InterruptedException e) { throw new IOException("cancelled"); }
    finally {
      pool.shutdownNow();
      boolean interrupted = Thread.interrupted();
      try { pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { interrupted = true; }
      if (interrupted) Thread.currentThread().interrupt();
    }
    List<String> names = Arrays.asList(slots);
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
      try (Response c = job.open(url, job.headers(url))) {
        int code = c.code();
        if (code != 200) {
          HttpFailure f = new HttpFailure(c.header("cf-mitigated") != null ? "cloudflare" : "http_" + code, code, url, "image", page);
          if (code != 429 && code < 500) throw f;
          why = f.getMessage(); last = f;
          throw new IOException(why);
        }
        long expected = c.length(), n = 0;
        try (InputStream in = c.body(); OutputStream out = new FileOutputStream(part)) {
          byte[] b = new byte[32768];
          for (int r; (r = in.read(b)) != -1; n += r) { if (job.cancelled() || Thread.currentThread().isInterrupted()) throw new IOException("cancelled"); out.write(b, 0, r); }
        }
        String ext = ImageValidator.type(part);
        if ((expected >= 0 && n != expected) || ext == null || !job.decodes(part)) throw new IOException("bad_image");
        Files.move(part.toPath(), new File(dir, stem + "." + ext).toPath(), StandardCopyOption.REPLACE_EXISTING);
        return stem + "." + ext;
      } catch (HttpFailure e) { part.delete(); if (e.code != 429 && e.code < 500) throw e; }
      catch (IOException e) { why = String.valueOf(e.getMessage()); part.delete(); }
      try { Thread.sleep(400L << attempt); } catch (InterruptedException e) { throw new IOException("cancelled"); }
    }
    if (last != null && !job.cancelled()) throw last;
    throw new IOException(job.cancelled() ? "cancelled" : "download_failed:" + why);
  }
}
