package mon.launcher

import android.content.Context
import java.io.File
import java.io.InputStream
import java.net.URLDecoder

/**
 * [received] equals [total] once the whole file is in and it's being checked.
 * [step] is set while a video is prepared after that, [done] (0..1) says how far.
 */
class UploadProgress(
    val name: String,
    val received: Long,
    val total: Long,
    val step: WallpaperLibrary.Step? = null,
    val done: Float = 0f,
) {
    val checking get() = received >= total && step == null
}

/** Stops after the first upload. [onUploaded] and [onRejected] run on a background thread. */
class UploadServer(
    private val library: WallpaperLibrary,
    /** Blurred wallpaper PNG for the page background, or null. */
    private val backdrop: () -> ByteArray?,
    private val onUploaded: (file: File, apply: Boolean) -> Unit,
    /** A file was refused, with the reason the phone also gets. The server keeps waiting for another. */
    private val onRejected: (reason: String) -> Unit = {},
    /** While a file arrives and is checked, for the TV's loading screen. */
    private val onProgress: (UploadProgress) -> Unit = {},
    /** The page then warns about video wallpapers, see [lowMemoryForVideo]. */
    private val lowMemory: Boolean = false,
) {
    private val server = LanServer { request ->
        when {
            request.method == "GET" && request.path == "/" ->
                LanServer.Response(
                    200, "text/html; charset=utf-8",
                    PAGE.replace(MEMORY_NOTE, if (lowMemory) " $LOW_MEMORY_VIDEO_WARNING" else "").toByteArray(),
                )
            request.method == "GET" && request.path == "/backdrop.png" ->
                backdrop()?.let { LanServer.Response(200, "image/png", it) } ?: LanServer.Response.text(404, "No wallpaper")
            request.method == "GET" && request.path == "/status" ->
                LanServer.Response(200, "application/json", statusJson().toByteArray())
            request.method == "POST" && request.path == "/upload" -> upload(request)
            else -> LanServer.Response.text(404, "Not found")
        }
    }

    fun address(context: Context): String? = server.address(context)

    /** Set by [stop]: a file that's still arriving or being prepared is dropped, not kept. */
    @Volatile private var cancelled = false

    fun start(): Boolean {
        cancelled = false
        return server.start()
    }

    /** Also cancels an upload in progress, at any point before it's reported with [onUploaded]. */
    fun stop() {
        cancelled = true
        server.stop()
    }

    /** What the TV last said about the file it's getting. Null before one starts and after one is refused. */
    @Volatile private var latest: UploadProgress? = null

    private fun report(progress: UploadProgress) {
        latest = progress
        onProgress(progress)
    }

    /**
     * For the page, which asks about once a second after it has sent the last byte: only the TV knows
     * when the whole file is in (then the page may be closed) and how far the video's glass frames are.
     */
    private fun statusJson(): String {
        val now = latest
        val stage = when {
            now == null -> "idle"
            now.step == WallpaperLibrary.Step.Glass -> "glass"
            now.step == WallpaperLibrary.Step.Picture -> "finishing"
            now.checking -> "checking"
            else -> "receiving"
        }
        return """{"stage":"$stage","done":${now?.done?.coerceIn(0f, 1f) ?: 0f}}"""
    }

    private fun upload(request: LanServer.Request): LanServer.Response {
        val length = request.headers["content-length"]?.toLongOrNull()
        if (length == null || length <= 0) return LanServer.Response.text(411, "Missing file")
        val name = runCatching { URLDecoder.decode(request.headers["x-filename"] ?: "wallpaper.jpg", "UTF-8") }
            .getOrDefault("wallpaper.jpg")
        val apply = request.headers["x-apply"] == "1"
        report(UploadProgress(name, 0, length))
        var reported = 0L
        val body = LimitedStream(request.body, length) { received ->
            // About every 1%, and once more when everything is in and the check starts.
            if (received == length || received - reported >= length / 100) {
                reported = received
                report(UploadProgress(name, received, length))
            }
        }
        return try {
            var lastStep: WallpaperLibrary.Step? = null
            var lastDone = -1f
            val file = library.save(name, body, expectedBytes = length, isActive = { !cancelled }) { step, done ->
                // About every 1%, so the TV isn't redrawn for every frame.
                if (step != lastStep || done - lastDone >= 0.01f) {
                    lastStep = step
                    lastDone = done
                    report(UploadProgress(name, length, length, step, done))
                }
            }
            // Before the phone is told it's done: otherwise the TV shows an empty tile and the old wallpaper
            // for a few seconds after the page says so.
            report(UploadProgress(name, length, length, WallpaperLibrary.Step.Picture, 1f))
            if (!cancelled) library.prepare(file, asWallpaper = apply)
            LanServer.Response.text(200, file.name).let {
                LanServer.Response(it.code, it.type, it.body) {
                    // Cancelled on the TV after the file was ready: it isn't kept, and nothing is told.
                    if (cancelled) {
                        library.delete(file)
                    } else {
                        server.stop()
                        onUploaded(file, apply)
                    }
                }
            }
        } catch (e: Exception) {
            logProblem("Wallpaper upload rejected: ${e.message}")
            latest = null
            if (!cancelled) onRejected(e.message ?: "Upload failed")
            LanServer.Response.text(400, e.message ?: "Upload failed")
        }
    }

    /** Reads at most [length] bytes of the request body. [onRead] gets the total read so far. */
    private class LimitedStream(
        private val input: InputStream,
        private val length: Long,
        private val onRead: (Long) -> Unit,
    ) : InputStream() {
        private var remaining = length
        override fun read(): Int = if (remaining <= 0) -1 else input.read().also { if (it >= 0) { remaining--; onRead(length - remaining) } }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) { remaining -= n; onRead(length - remaining) }
            return n
        }
    }

    companion object {
        private const val MEMORY_NOTE = "<!--memory-->"
        private val PAGE = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="theme-color" content="#16161a">
<title>Send a wallpaper · MonLauncher</title>
<style>
  :root { color-scheme: dark; --text: #fff; --dim: rgba(255,255,255,.62); --faint: rgba(255,255,255,.4); }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html { background: #16161a; }
  body {
    margin: 0;
    /* 100vh is too tall on some mobile browsers. dvh fixes that. */
    min-height: 100vh; min-height: 100dvh;
    display: flex; align-items: center; justify-content: center;
    padding: max(20px, env(safe-area-inset-top)) max(16px, env(safe-area-inset-right)) max(20px, env(safe-area-inset-bottom)) max(16px, env(safe-area-inset-left));
    font: 16px/1.45 Inter, system-ui, sans-serif;
    /* No background, so the backdrop shows through. */
    color: var(--text); overflow-x: hidden;
  }
  .backdrop { position: fixed; inset: -60px; z-index: -2; background: #23232a center / cover no-repeat; filter: blur(40px) saturate(1.15); transform: scale(1.1); }
  .scrim { position: fixed; inset: 0; z-index: -1; background: rgba(0,0,0,.40); }

  .panel {
    width: min(460px, 100%); padding: 14px; border-radius: 26px;
    background: rgba(30,30,36,.42);
    -webkit-backdrop-filter: blur(28px) saturate(1.15); backdrop-filter: blur(28px) saturate(1.15);
    box-shadow: inset 0 1px 0 rgba(255,255,255,.26), inset 0 0 0 1px rgba(255,255,255,.12), 0 24px 60px rgba(0,0,0,.35);
  }
  .head { padding: 10px 14px 16px; }
  .eyebrow { color: var(--dim); font-size: 14px; }
  h1 { margin: 2px 0 0; font-size: 24px; font-weight: 600; letter-spacing: -.01em; }

  .tile {
    position: relative; display: grid; place-items: center; width: 100%; aspect-ratio: 16 / 9;
    border: 0; border-radius: 12px; cursor: pointer; color: var(--text); font: inherit; overflow: hidden;
    background: linear-gradient(rgba(92,92,99,.55), rgba(62,62,68,.55));
    box-shadow: 0 3px 10px rgba(0,0,0,.3);
    transition: transform .18s ease, box-shadow .18s ease;
  }
  .tile::after {
    content: ""; position: absolute; inset: 0; border-radius: inherit; pointer-events: none; opacity: 0; transition: opacity .18s ease;
    background: linear-gradient(rgba(255,255,255,.08), transparent 45%);
    box-shadow: inset 0 0 0 1px rgba(255,255,255,.32);
  }
  .tile:hover, .tile:focus-visible, .tile.over { transform: scale(1.02); box-shadow: 0 10px 24px rgba(0,0,0,.45); outline: none; }
  .tile:hover::after, .tile:focus-visible::after, .tile.over::after { opacity: 1; }
  .tile .label { text-align: center; }
  .tile .label b { display: block; font-size: 18px; font-weight: 500; }
  .tile .label span { display: block; color: var(--dim); font-size: 14px; padding: 0 16px; }
  .tile .label span.error { color: #ff9f97; font-size: 15px; margin: 4px 0; }
  .tile img, .tile video { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; }
  .tile.has-photo { cursor: default; }
  .tile.has-photo:hover { transform: none; box-shadow: 0 3px 10px rgba(0,0,0,.3); }
  .tile.has-photo::after { opacity: 0 !important; }

  .row { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 14px; margin-top: 6px; border-radius: 12px; }
  .row span { font-weight: 500; }

  .row { cursor: pointer; user-select: none; -webkit-user-select: none; }

  /* A button, not a checkbox, so it looks the same in every browser. */
  .switch {
    position: relative; display: block; flex: none; width: 51px; height: 31px; padding: 0; border: 0; border-radius: 99px;
    background: rgba(255,255,255,.18); cursor: pointer; transition: background .2s ease;
  }
  .switch::after {
    content: ""; position: absolute; top: 2px; left: 2px; width: 27px; height: 27px; border-radius: 50%;
    background: #fff; box-shadow: 0 2px 6px rgba(0,0,0,.3); transition: transform .2s ease, background .2s ease;
  }
  .switch[aria-checked="true"] { background: rgba(255,255,255,.88); }
  .switch[aria-checked="true"]::after { transform: translateX(20px); background: #1c1c21; }
  .switch:focus-visible { outline: 2px solid rgba(255,255,255,.6); outline-offset: 2px; }

  .status { padding: 4px 14px 10px; min-height: 44px; }
  .name { font-weight: 500; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .note { color: var(--dim); font-size: 14px; }
  .bar { height: 4px; margin: 10px 0 2px; border-radius: 99px; background: rgba(255,255,255,.14); overflow: hidden; }
  .bar i { display: block; height: 100%; width: 0; border-radius: inherit; background: #fff; transition: width .15s linear; }
  .error { color: #ff9f97; }

  /* Over the preview from the moment a file is chosen: says what's happening to it now. */
  .stage {
    position: absolute; inset: 0; display: grid; place-content: center; justify-items: center; gap: 4px; text-align: center;
    padding: 0 16px; background: rgba(0,0,0,.55);
  }
  .stage b { font-size: 22px; font-weight: 600; }
  .stage span { color: rgba(255,255,255,.8); font-size: 15px; }
  /* Turns while something is going on. A check mark once it's done, nothing if the TV can't be reached. */
  .stage i {
    width: 28px; height: 28px; margin-bottom: 6px; border-radius: 50%; font-style: normal;
    border: 3px solid rgba(255,255,255,.25); border-top-color: #fff; animation: turn .9s linear infinite;
  }
  .stage.ok i { border: 0; animation: none; font-size: 28px; line-height: 28px; }
  .stage.ok i::before { content: "\2713"; }
  .stage.lost i { display: none; }
  @keyframes turn { to { transform: rotate(360deg); } }
  [hidden] { display: none !important; }
</style>
</head>
<body>
  <div class="backdrop" id="backdrop"></div>
  <div class="scrim"></div>

  <main class="panel">
    <div class="head">
      <div class="eyebrow">MonLauncher</div>
      <h1>Send a wallpaper</h1>
    </div>

    <button class="tile" id="pick" type="button">
      <div class="label" id="label"><b>Choose a photo or video</b><span>Landscape looks best. Videos: up to 4K, 60 fps, 1 minute and 200 MB, no sound.<!--memory--></span></div>
    </button>
    <input id="file" type="file" accept="image/jpeg,image/png,image/webp,video/mp4,video/quicktime,video/webm,video/x-matroska,.mkv,.m4v" hidden>

    <div class="row" id="applyRow">
      <span>Set as wallpaper</span>
      <button class="switch" id="apply" type="button" role="switch" aria-checked="true" aria-label="Set as wallpaper"></button>
    </div>

    <div class="status" id="status">
      <div class="note">Nothing has been sent yet. The file you choose goes to the TV and is kept with its wallpapers.</div>
    </div>
  </main>

<script>
  var pick = document.getElementById("pick"), file = document.getElementById("file"),
      statusBox = document.getElementById("status"), applyRow = document.getElementById("applyRow"),
      toggle = document.getElementById("apply");
  var sending = false, apply = true;

  // The whole row toggles the switch.
  applyRow.onclick = function () {
    apply = !apply;
    toggle.setAttribute("aria-checked", apply ? "true" : "false");
  };

  var bg = new Image();
  bg.onload = function () { document.getElementById("backdrop").style.backgroundImage = "url(backdrop.png)"; };
  bg.src = "backdrop.png";

  pick.onclick = function () { if (!sending) file.click(); };
  file.onchange = function () { if (file.files[0]) send(file.files[0]); };
  pick.ondragover = function (e) { e.preventDefault(); pick.classList.add("over"); };
  pick.ondragleave = function () { pick.classList.remove("over"); };
  pick.ondrop = function (e) { e.preventDefault(); pick.classList.remove("over"); if (!sending && e.dataTransfer.files[0]) send(e.dataTransfer.files[0]); };

  // Not called "status": that name is taken by the window, and anything put in it turns into text.
  function show(html) { statusBox.innerHTML = html; }
  function esc(t) { var d = document.createElement("div"); d.textContent = t; return d.innerHTML; }
  function mb(n) { return n >= 10e6 ? String(Math.round(n / 1e6)) : (n / 1e6).toFixed(1); }

  // The same limits as on the TV, so a file that's too large is refused before it's sent.
  var MAX_VIDEO = 200e6, MAX_PHOTO = 60e6;

  function send(f) {
    var isVideo = (f.type || "").indexOf("video/") === 0 || /\.(mp4|m4v|mov|webm|mkv)$/i.test(f.name);
    var limit = isVideo ? MAX_VIDEO : MAX_PHOTO;
    if (f.size > limit) {
      failed("That file is too large", "It's " + mb(f.size) + " MB. " + (isVideo ? "Videos" : "Photos") + " can be up to " + (limit / 1e6) + " MB.", "Nothing was sent.");
      return;
    }
    sending = true;
    // True once the TV says it has the whole file. From then on the page isn't needed.
    var arrived = false, finished = false, asking = null;
    var preview = document.createElement(isVideo ? "video" : "img");
    preview.src = URL.createObjectURL(f);
    if (isVideo) { preview.muted = true; preview.loop = true; preview.autoplay = true; preview.setAttribute("playsinline", ""); }
    else preview.alt = "";
    pick.classList.add("has-photo");
    document.getElementById("label").hidden = true;
    pick.appendChild(preview);
    var stage = document.createElement("div");
    stage.className = "stage";
    stage.innerHTML = "<i></i><b></b><span></span>";
    pick.appendChild(stage);
    applyRow.hidden = true;
    show('<div class="name">' + esc(f.name) + '</div><div class="bar"><i id="fill"></i></div><div class="note" id="what"></div>');
    var fill = document.getElementById("fill"), what = document.getElementById("what");

    function say(title, sub, look) {
      stage.className = "stage" + (look ? " " + look : "");
      stage.querySelector("b").textContent = title;
      stage.querySelector("span").textContent = sub;
    }
    function stopAsking() { if (asking) clearInterval(asking); asking = null; }
    // Leaving while the file is still on its way loses it, so the browser asks first.
    function guard(on) { window.onbeforeunload = on ? function (e) { e.preventDefault(); e.returnValue = ""; return ""; } : null; }

    say("Uploading 0%", "Keep this page open");
    what.textContent = "Uploading to the TV: 0 of " + mb(f.size) + " MB. Not saved yet.";
    guard(true);

    var x = new XMLHttpRequest();
    x.open("POST", "upload");
    x.setRequestHeader("X-Filename", encodeURIComponent(f.name));
    x.setRequestHeader("X-Apply", apply ? "1" : "0");
    x.upload.onprogress = function (e) {
      if (!e.lengthComputable || arrived) return;
      var part = e.loaded / e.total;
      fill.style.width = (part * 100) + "%";
      say("Uploading " + Math.floor(part * 100) + "%", "Keep this page open");
      what.textContent = "Uploading to the TV: " + mb(e.loaded) + " of " + mb(e.total) + " MB. Not saved yet.";
    };
    // The last byte has left this device. The TV says when it has them all.
    x.upload.onload = function () {
      if (finished) return;
      fill.style.width = "100%";
      say("Finishing the upload", "Keep this page open a moment");
      what.textContent = "Waiting for the TV to confirm it has the whole file.";
      asking = setInterval(ask, 1000);
      ask();
    };
    function ask() {
      var s = new XMLHttpRequest();
      s.open("GET", "status");
      s.timeout = 3000;
      s.onload = function () {
        if (finished || s.status !== 200) return;
        var now;
        try { now = JSON.parse(s.responseText); } catch (e) { return; }
        if (now.stage !== "checking" && now.stage !== "glass" && now.stage !== "finishing") return;
        arrived = true;
        guard(false);
        if (now.stage === "glass") {
          var pct = Math.floor(now.done * 100);
          fill.style.width = pct + "%";
          say("Uploaded", "The TV is preparing the video: " + pct + "%");
        } else if (now.stage === "finishing") {
          fill.style.width = "100%";
          say("Uploaded", isVideo ? "The TV is finishing up" : "The TV is preparing the picture");
        } else {
          say("Uploaded", "The TV is checking the file");
        }
        what.textContent = "The TV has the whole file. You can close this page: the TV finishes by itself" +
          (isVideo ? ", in about a minute," : "") + " and its screen says so if it can't use the file.";
      };
      s.send();
    }
    x.onload = function () {
      finished = true;
      stopAsking();
      guard(false);
      if (x.status === 200) {
        fill.style.width = "100%";
        say("Done", apply ? "It's your wallpaper now" : "Saved to the TV's wallpapers", "ok");
        what.textContent = "You can close this page. " +
          (isVideo && apply ? "The TV shows the first frame, then starts the video. " : "") +
          "To send another one, open the upload screen on the TV again.";
      } else {
        failed("The TV couldn’t use that file", x.responseText || "It didn't say why.", "Nothing was saved on the TV. It's still waiting for a file.");
      }
    };
    x.onerror = function () {
      finished = true;
      stopAsking();
      guard(false);
      if (arrived) {
        // The TV had everything, so it may well have finished. Only its screen knows.
        say("Lost touch with the TV", "Look at the TV", "lost");
        what.textContent = "The file had arrived before the connection closed. The TV's screen shows whether it was saved. " +
          "If Back was pressed on the TV, it wasn't.";
      } else {
        failed("The upload stopped", "The TV can't be reached. Is the upload screen still open on it, and is this device on the same Wi-Fi?", "Nothing was saved on the TV.");
      }
    };
    x.send(f);
  }

  function failed(title, message, note) {
    sending = false;
    window.onbeforeunload = null;
    pick.classList.remove("has-photo");
    var old = pick.querySelectorAll("img, video, .stage");
    for (var i = 0; i < old.length; i++) old[i].remove();
    var label = document.getElementById("label");
    label.innerHTML = '<b>' + esc(title) + '</b><span class="error">' + esc(message) + '</span><span>Choose another one</span>';
    label.hidden = false;
    applyRow.hidden = false;
    file.value = "";
    show('<div class="note">' + esc(note) + '</div>');
  }
</script>
</body>
</html>
"""
    }
}
