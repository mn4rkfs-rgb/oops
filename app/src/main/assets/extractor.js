// oops! chapter extractor (original implementation)
(async function () {
  const LAZY = ['data-src', 'data-lazy-src', 'data-original', 'src'];
  const JUNK = /placeholder|spinner|avatar|favicon|logo|\.svg(\?|$)/i;
  const found = new Map();
  function collect() {
    for (const img of document.querySelectorAll('img')) {
      const raw = LAZY.map(a => img.getAttribute(a))
        .find(v => v && !v.startsWith('data:') && !JUNK.test(v));
      if (!raw) continue;
      let url;
      try { url = new URL(raw.trim(), location.href).href; } catch (e) { continue; }
      if (!/^https?:/.test(url)) continue;
      const r = img.getBoundingClientRect();
      if (img.naturalWidth > 1 && img.naturalWidth < 300) continue;
      if (!found.has(url)) found.set(url, { url, y: r.top + window.scrollY });
    }
  }
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  let still = 0, lastY = -1;
  for (let i = 0; i < 400 && still < 6; i++) {
    collect();
    window.scrollBy(0, 600);
    await sleep(250);
    still = Math.abs(window.scrollY - lastY) < 2 ? still + 1 : 0;
    lastY = window.scrollY;
  }
  collect();
  const images = [...found.values()].sort((a, b) => a.y - b.y).map(x => x.url);
  OopsBridge.onResult(JSON.stringify({ title: document.title, page: location.href, images }));
})();