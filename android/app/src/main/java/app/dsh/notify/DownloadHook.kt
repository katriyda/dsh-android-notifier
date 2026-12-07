package app.dsh.notify

/**
 * Page-side shim that turns the download menu's blob links into files the app can save.
 *
 * The file actions plugin fetches the bytes and clicks an `<a download=… href="blob:…">`;
 * Chromium WebView drops that click, so the shim reads the blob in chunks and streams it
 * to [DshBridge]. http(s) links are left alone and reach the WebView download listener.
 */
object DownloadHook {

    val SCRIPT: String = """
        (function () {
          if (window.__dshDownloadHook) return;
          var bridge = window.DshNotify;
          if (!bridge || typeof bridge.downloadStart !== 'function') return;
          window.__dshDownloadHook = true;

          var CHUNK = 1048576;

          function readBase64(blob) {
            return new Promise(function (resolve, reject) {
              var reader = new FileReader();
              reader.onload = function () {
                var text = String(reader.result || '');
                var comma = text.indexOf(',');
                resolve(comma < 0 ? '' : text.slice(comma + 1));
              };
              reader.onerror = function () { reject(reader.error || new Error('read failed')); };
              reader.readAsDataURL(blob);
            });
          }

          function reportFailure(name) {
            try { bridge.downloadFailed(String(name || 'file')); } catch (error) {}
          }

          async function save(link) {
            var name = link.getAttribute('download') || 'file';
            try {
              var response = await fetch(link.href);
              if (!response.ok) throw new Error('fetch ' + response.status);
              var blob = await response.blob();
              var id = bridge.downloadStart(String(name), String(blob.type || ''));
              if (!id) return;
              for (var start = 0; start < blob.size; start += CHUNK) {
                var piece = blob.slice(start, Math.min(start + CHUNK, blob.size));
                if (!bridge.downloadChunk(id, await readBase64(piece))) {
                  bridge.downloadCancel(id);
                  return;
                }
              }
              bridge.downloadEnd(id);
            } catch (error) {
              reportFailure(name);
            }
          }

          var click = HTMLAnchorElement.prototype.click;
          HTMLAnchorElement.prototype.click = function () {
            try {
              var href = String(this.href || '');
              if (this.hasAttribute('download') && (href.indexOf('blob:') === 0 || href.indexOf('data:') === 0)) {
                save(this);
                return;
              }
            } catch (error) {}
            return click.apply(this, arguments);
          };
        })();
    """.trimIndent()
}
