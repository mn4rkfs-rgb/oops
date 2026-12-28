package com.oops.engine;
public final class HttpFailure extends java.io.IOException {
  public final int code, page; public final String url, source;
  public HttpFailure(String reason, int code, String url, String source, int page) { super(reason); this.code = code; this.url = url; this.source = source; this.page = page; }
}
