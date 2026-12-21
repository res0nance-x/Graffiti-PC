package r3.gui

import r3.graffiti.CustomTempFileManagerFactory
import r3.graffiti.GraffitiAPI
import r3.graffiti.GraffitiP2P
import r3.graffiti.SoundDebouncer
import r3.http.HandlerFactory
import r3.http.RequestLogRouter
import r3.http.WebServer
import r3.key.Key128
import r3.org.json.JSONObject
import r3.pke.name
import java.awt.Toolkit
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

fun main(args: Array<String>) {
	cli(args)
}

fun cli(args: Array<String>) {
	// ── CLI flags ─────────────────────────────────────────────────────────────
	val dirIdx = args.indexOf("--dir")
	val dir = if (dirIdx >= 0 && dirIdx + 1 < args.size) File(args[dirIdx + 1])
	else {
		System.err.println("Usage: graffiti --dir <storage-dir> [--port <http-port>] [--p2p-port <p2p-port>] [--api-token <token>] [--headless] [--allow-internet] [--server-only] [--relay] [--bridge] [--quota <quota-mb>] [--debug]"); return
	}
	val debug = "--debug" in args
	if (debug) {
		r3.io.debug = { msg -> println("[DEBUG] $msg") }
	}
	val allowInternet = "--allow-internet" in args
	val serverOnly = "--server-only" in args
	val headless = "--headless" in args
	val relay = "--relay" in args
	val bridge = "--bridge" in args
	val portIdx = args.indexOf("--port")
	val httpPort = if (portIdx >= 0 && portIdx + 1 < args.size) args[portIdx + 1].toIntOrNull() ?: 0 else 0
	val p2pPortIdx = args.indexOf("--p2p-port")
	val p2pPort = if (p2pPortIdx >= 0 && p2pPortIdx + 1 < args.size) args[p2pPortIdx + 1].toIntOrNull() else null
	val apiTokenIdx = args.indexOf("--api-token")
	val apiToken = if (apiTokenIdx >= 0 && apiTokenIdx + 1 < args.size) args[apiTokenIdx + 1].takeIf { it.isNotBlank() } else null
	val quotaIdx = args.indexOf("--quota")
	val quotaMb = if (quotaIdx >= 0 && quotaIdx + 1 < args.size) args[quotaIdx + 1].toLongOrNull() else null
	val relayMaxSizeIdx = args.indexOf("--relay-max-size")
	val relayMaxSizeMb = if (relayMaxSizeIdx >= 0 && relayMaxSizeIdx + 1 < args.size) args[relayMaxSizeIdx + 1].toLongOrNull() else null
	val autoDownloadIdx = args.indexOf("--auto-download-threshold")
	val autoDownloadMb = if (autoDownloadIdx >= 0 && autoDownloadIdx + 1 < args.size) args[autoDownloadIdx + 1].toLongOrNull() else null

	val p2p = GraffitiP2P(dir, relayEnabledAtStartup = relay, bridgeEnabledAtStartup = bridge)
	if (relayMaxSizeMb != null) {
		p2p.relayMaxContentSizeBytes = relayMaxSizeMb * 1024 * 1024L
	}
	if (autoDownloadMb != null) {
		p2p.autoDownloadThresholdBytes = autoDownloadMb * 1024 * 1024L
	}
	val soundDebouncer = SoundDebouncer()
	if (!headless) {
		p2p.addOnMessageReceivedListener { key ->
			soundDebouncer.tryTrigger {
				Toolkit.getDefaultToolkit().beep()
			}
		}
	}
	if (quotaMb != null) {
		p2p.setQuotaBytes(quotaMb * 1024 * 1024)
	}
	if (p2pPort != null) {
		p2p.defaultP2PPort = p2pPort
	}
	println("Server identity: ${p2p.serverIdentity.key.name}")
	if (serverOnly) {
		val startPort = p2pPort ?: 38214
		p2p.defaultP2PPort = startPort
		p2p.startTCPServer(startPort)
		val actualP2PPort = p2p.serverPort ?: startPort
		println("P2P server started on port $actualP2PPort. Press Enter to stop.")
		readlnOrNull()
		println("Stopping server...")
		p2p.stopTCPServer()
		return
	}
	// Auto-start P2P server if --p2p-port was provided.
	if (p2pPort != null) {
		p2p.startTCPServer(p2pPort)
		println("P2P server started on port $p2pPort")
	}
	val webserver = WebServer(
		"localhost",
		httpPort,
		p2p.tmpDir
	)
	val startupKey = Key128.randomKey()
	val apiTokens = if (apiToken != null) setOf(apiToken) else emptySet()
	val authHandler = HandlerFactory.createAuthHandler(startupKey, apiTokens = apiTokens)
	webserver.handlers.add(HandlerFactory.createHostOriginHandler())
	webserver.handlers.add(authHandler)
	webserver.handlers.add(RequestLogRouter(errorsOnly = true))
	webserver.handlers.add(HandlerFactory.createFileHandler(NativeResources.webDir))
	val windowPlacementStore = WindowPlacementStore(dir)
	DesktopPackManager.windowPlacementStore = windowPlacementStore
	val api = GraffitiAPI(
		p2p,
		{ json ->
			webserver.sendToAllWebSockets(json.toString())
		}
	).apply {
		addOnOpenPackListener { source, fileName, password ->
			DesktopPackManager.openPack(source, fileName, password, allowInternet)
		}
		addOnOpenPackInstanceListener { pack, title ->
			DesktopPackManager.openPackInstance(pack, title)
		}
		addOnClosePackListener { sessionId ->
			DesktopPackManager.closePack(sessionId)
		}
		addOnGetVersionListener {
			try {
				NativeResources.webDir.resolve("build-date.txt")
					.takeIf { it.exists() }
					?.readText()?.trim()
					?.takeIf { it.isNotEmpty() }
					?: run {
						val codeSource = NativeResources::class.java.protectionDomain?.codeSource?.location
						val timestamp = codeSource?.let {
							runCatching { File(it.toURI()).lastModified() }.getOrNull()
						}?.takeIf { it > 0L } ?: System.currentTimeMillis()
						java.time.Instant.ofEpochMilli(timestamp)
							.atZone(java.time.ZoneId.systemDefault())
							.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd:HH"))
					}
			} catch (_: Exception) {
				"Unknown"
			}
		}
		addOnOpenUrlListener { targetUrl ->
			try {
				if (!java.awt.GraphicsEnvironment.isHeadless() &&
					java.awt.Desktop.isDesktopSupported() &&
					java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)
				) {
					java.awt.Desktop.getDesktop().browse(java.net.URI(targetUrl))
					true
				} else {
					val os = System.getProperty("os.name").lowercase()
					when {
						os.contains("win") -> ProcessBuilder("cmd", "/c", "start", "\"\"", targetUrl).start()
						os.contains("mac") -> ProcessBuilder("open", targetUrl).start()
						else -> ProcessBuilder("xdg-open", targetUrl).start()
					}
					true
				}
			} catch (_: Exception) {
				false
			}
		}
	}
	webserver.handlers.add(api)
	webserver.webSocketListeners.add(api.eventHub)
	webserver.tempFileManagerFactory = CustomTempFileManagerFactory { p2p.tmpDir }

	webserver.start(0, true)
	val actualHttpPort = webserver.myServerSocket.localPort
	val currentPid = ProcessHandle.current().pid()
	val effectiveToken = apiToken ?: authHandler.authSecret.arr.toHexString()
	val apiFile = File(dir, "api.json")
	apiFile.writeText(
		JSONObject()
			.put("port", actualHttpPort)
			.put("url", "http://localhost:$actualHttpPort")
			.put("wsUrl", "ws://localhost:$actualHttpPort/api/events")
			.put("token", effectiveToken)
			.put("pid", currentPid)
			.toString(2) + "\n"
	)
	runCatching {
		Files.setPosixFilePermissions(apiFile.toPath(), PosixFilePermissions.fromString("rw-------"))
	}

	val stopLatch = CountDownLatch(1)
	var cleanedUp = false
	val cleanupLock = Any()
	val cleanup: () -> Unit = {
		synchronized(cleanupLock) {
			if (!cleanedUp) {
				cleanedUp = true
				runCatching {
					if (apiFile.exists()) {
						val filePid = runCatching { JSONObject(apiFile.readText()).optLong("pid", -1L) }.getOrDefault(-1L)
						if (filePid == currentPid || filePid == -1L) {
							apiFile.delete()
						}
					}
				}
				runCatching { webserver.stop() }
				runCatching { p2p.stopTCPServer() }
			}
		}
	}
	val shutdownHook = Thread {
		stopLatch.countDown()
		cleanup()
	}
	Runtime.getRuntime().addShutdownHook(shutdownHook)

	try {
		if (headless) {
			println("Graffiti API listening on http://localhost:$actualHttpPort (ws://localhost:$actualHttpPort/api/events)")
			println("Discovery file: ${apiFile.absolutePath}")
			println("Press Enter or Ctrl+C to stop...")
			thread(isDaemon = true, name = "Graffiti-Stdin-Waiter") {
				runCatching {
					val line = BufferedReader(InputStreamReader(System.`in`)).readLine()
					if (line != null) {
						stopLatch.countDown()
					}
				}
			}
			stopLatch.await()
			return
		}

		val url = "http://localhost:$actualHttpPort/$startupKey"
		val isWindows = System.getProperty("os.name").lowercase().contains("win")
		var useBrowserFallback = !isWindows

		if (isWindows) {
			try {
				WebView(true).use { webView ->
					webView
						.setTitle("Graffiti")
						.setIcon(NativeResources.webDir.resolve("favicon.ico"))
						.restoreAndTrackPlacement(windowPlacementStore, WindowPlacementStore.KEY_MAIN, 1200, 800)
						.also { if (!allowInternet) it.init(networkGuardScript()) }
						.navigate(url)
						.run()
				}
			} catch (t: Throwable) {
				System.err.println("Could not open custom webview: ${t.message}")
				useBrowserFallback = true
			}
		}

		if (useBrowserFallback) {
			println("Opening browser at $url")
			try {
				if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop()
						.isSupported(java.awt.Desktop.Action.BROWSE)
				) {
					java.awt.Desktop.getDesktop().browse(java.net.URI(url))
				} else {
					System.err.println("Please open the following URL in your browser: $url")
				}
			} catch (e: Exception) {
				System.err.println("Failed to open browser automatically: ${e.message}")
				System.err.println("Please open the following URL in your browser: $url")
			}
			println("Press Enter to stop the server...")
			readlnOrNull()
			println("Stopping server...")
		}
	} finally {
		runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
		cleanup()
	}
}

/**
 * JavaScript injected via webview_init before every page load.
 * Overrides `fetch`, `XMLHttpRequest`, and `WebSocket` to throw on any URL
 * whose host is not localhost / 127.0.0.1 / ::1.
 *
 * This runs as belt-and-suspenders alongside the HTTP Content-Security-Policy
 * header which already blocks external resources at the browser-engine level.
 */
private fun networkGuardScript() = """
(function () {
    'use strict';
    function isLocal(url) {
        try {
            const u = new URL(url, location.href);
            const h = u.hostname;
            return h === 'localhost' || h === '127.0.0.1' || h === '[::1]' || h === '';
        } catch (_) {
            return true; // relative URLs are always local
        }
    }

    // ── fetch() ──────────────────────────────────────────────────────────────
    const _fetch = window.fetch;
    window.fetch = function (input, init) {
        const url = input instanceof Request ? input.url : String(input);
        if (!isLocal(url)) {
            console.warn('[network-guard] Blocked external fetch:', url);
            return Promise.reject(new TypeError('External network access is disabled'));
        }
        return _fetch.call(this, input, init);
    };

    // ── XMLHttpRequest ───────────────────────────────────────────────────────
    const _xhrOpen = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (method, url) {
        if (!isLocal(String(url))) {
            console.warn('[network-guard] Blocked external XHR:', url);
            throw new TypeError('External network access is disabled');
        }
        return _xhrOpen.apply(this, arguments);
    };

    // ── WebSocket ────────────────────────────────────────────────────────────
    const _WS = window.WebSocket;
    function GuardedWebSocket(url, protocols) {
        if (!isLocal(String(url))) {
            console.warn('[network-guard] Blocked external WebSocket:', url);
            throw new TypeError('External network access is disabled');
        }
        return protocols != null ? new _WS(url, protocols) : new _WS(url);
    }
    GuardedWebSocket.prototype = _WS.prototype;
    GuardedWebSocket.CONNECTING = _WS.CONNECTING;
    GuardedWebSocket.OPEN       = _WS.OPEN;
    GuardedWebSocket.CLOSING    = _WS.CLOSING;
    GuardedWebSocket.CLOSED     = _WS.CLOSED;
    window.WebSocket = GuardedWebSocket;
})();
""".trimIndent()

