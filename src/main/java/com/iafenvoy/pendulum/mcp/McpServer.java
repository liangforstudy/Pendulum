package com.iafenvoy.pendulum.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.iafenvoy.pendulum.script.BaritoneHelper;
import com.iafenvoy.pendulum.script.ScriptEngine;
import com.iafenvoy.pendulum.util.ScreenInputHelper;
import com.iafenvoy.pendulum.util.VirtualKeys;
import com.mojang.logging.LogUtils;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.resources.language.I18n;
import org.slf4j.Logger;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Simple MCP (Model Context Protocol) JSON-RPC 2.0 server over TCP.
 * Exposes Pendulum's JS execution capabilities as MCP tools for AI agents.
 */
public final class McpServer {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new Gson();
    private static final String SERVER_NAME = "Pendulum MCP";
    private static final String SERVER_VERSION = "1.1.0";

    private static final McpServer INSTANCE = new McpServer();

    private ServerSocket serverSocket;
    private final ExecutorService clientThreads = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "Pendulum-MCP-Client");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean(false);
    private int currentPort;

    // ---- MCP Call Logging (replaces SSE + Web panel) ----
    private static final Path LOG_DIR = Paths.get("pendulum", "logs");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
            .withZone(ZoneId.systemDefault());
    private static final Object logLock = new Object();

    // ---- Video Frame Capture (experimental, use sparingly) ----
    private static volatile boolean videoCaptureActive = false;
    private static volatile byte[] videoFrameCache = null;
    private static volatile long videoFrameTime = 0;
    private static int videoFrameCounter = 0;
    private static final int VIDEO_FRAME_SKIP = 6; // capture every 6th frame (~10fps @ 60fps)

    private McpServer() {
    }

    public static McpServer getInstance() {
        return INSTANCE;
    }

    public boolean isRunning() {
        return this.running.get();
    }

    public int getPort() {
        return this.currentPort;
    }

    public CompletableFuture<Boolean> start(int port) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        if (this.running.get()) {
            future.complete(false);
            return future;
        }
        new Thread(() -> {
            try {
                this.serverSocket = new ServerSocket(port);
                this.currentPort = port;
                this.running.set(true);
                LOGGER.info("MCP server started on port {}", port);
                ScriptEngine.getInstance().setMcpConnected(true);
                future.complete(true);

                while (this.running.get()) {
                    try {
                        Socket client = this.serverSocket.accept();
                        this.clientThreads.submit(() -> this.handleClient(client));
                    } catch (IOException e) {
                        if (this.running.get()) {
                            LOGGER.error("MCP accept error", e);
                        }
                    }
                }
            } catch (IOException e) {
                LOGGER.error("Failed to start MCP server", e);
                this.running.set(false);
                future.completeExceptionally(e);
            }
        }, "Pendulum-MCP-Accept").start();
        return future;
    }

    public void stop() {
        this.running.set(false);
        ScriptEngine.getInstance().setMcpConnected(false);
        try {
            if (this.serverSocket != null && !this.serverSocket.isClosed()) {
                this.serverSocket.close();
            }
        } catch (IOException e) {
            LOGGER.warn("Error closing MCP server socket", e);
        }
        LOGGER.info("MCP server stopped.");
    }

    private void handleClient(Socket client) {
        try (client;
             BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null && this.running.get()) {
                if (line.isBlank()) continue;
                try {
                    String response = this.processMessage(line);
                    if (response != null) {
                        synchronized (writer) {
                            writer.write(response);
                            writer.newLine();
                            writer.flush();
                        }
                    }
                } catch (Exception e) {
                    LOGGER.error("Error processing MCP message", e);
                    this.sendError(writer, null, -32603, "Internal error: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            // Client disconnected
        } finally {
            // Never leave Shift/Ctrl/... held for the player after an agent goes away.
            if (!VirtualKeys.isEmpty()) ScreenInputHelper.releaseAllKeys();
        }
    }

    private String processMessage(String jsonStr) {
        JsonObject req;
        try {
            req = GSON.fromJson(jsonStr, JsonObject.class);
        } catch (Exception e) {
            return jsonRpcError(null, -32700, "Parse error");
        }

        String method = req.has("method") ? req.get("method").getAsString() : null;
        JsonPrimitive idPrim = req.has("id") ? req.get("id").getAsJsonPrimitive() : null;
        Object id = idPrim != null ? (idPrim.isNumber() ? idPrim.getAsLong() : idPrim.getAsString()) : null;

        if (method == null) {
            return jsonRpcError(id, -32600, "Invalid Request");
        }

        return switch (method) {
            case "initialize" -> this.handleInitialize(id, req);
            case "notifications/initialized" -> null; // No response for notifications
            case "tools/list" -> ScriptEngine.submitToGameThread(() -> this.handleToolsList(id));
            case "tools/call" -> this.handleToolsCall(id, req);
            default -> jsonRpcError(id, -32601, "Method not found: " + method);
        };
    }

    private String handleInitialize(Object id, JsonObject req) {
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", "2024-11-05");

        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", SERVER_NAME);
        serverInfo.addProperty("version", SERVER_VERSION);

        // Meta: tell the agent whether Baritone is available
        JsonObject meta = new JsonObject();
        meta.addProperty("baritoneInstalled", BaritoneHelper.isLoaded());
        meta.addProperty("preferBaritone", "When baritone is installed, use br.* functions (br.goto, br.mine, br.follow, etc.) for pathfinding/mining/farming tasks instead of manual mc.forward/mc.breakBlock loops.");
        meta.addProperty("hint", "Baritone functions: br.goto(x,y,z), br.mine('blockId',count), br.follow('type'), br.stop(), br.isActive(), br.command('raw command'), br.help()");
        serverInfo.add("meta", meta);

        result.add("serverInfo", serverInfo);

        JsonObject capabilities = new JsonObject();
        JsonObject toolsCap = new JsonObject();
        capabilities.add("tools", toolsCap);
        result.add("capabilities", capabilities);

        return jsonRpcResult(id, result);
    }

    private String handleToolsList(Object id) {
        JsonArray tools = new JsonArray();

        // ---- Core ----
        tools.add(makeTool("script/eval",
                I18n.get("pendulum.mcp.tool.eval"),
                jsonSchema("object",
                        jsonProperty("code", "string", I18n.get("pendulum.mcp.tool.eval.param.code")))));

        tools.add(makeTool("script/evalAsync",
                I18n.get("pendulum.mcp.tool.eval_async"),
                jsonSchema("object",
                        jsonProperty("code", "string", I18n.get("pendulum.mcp.tool.eval_async.param.code")))));

        tools.add(makeTool("script/status",
                I18n.get("pendulum.mcp.tool.status"),
                jsonSchema("object", jsonProperty("_", "string", I18n.get("pendulum.mcp.tool.no_params")))));

        tools.add(makeTool("script/abort",
                I18n.get("pendulum.mcp.tool.abort"),
                jsonSchema("object", jsonProperty("_", "string", I18n.get("pendulum.mcp.tool.no_params")))));

        tools.add(makeTool("health",
                I18n.get("pendulum.mcp.tool.health"),
                jsonSchema("object", jsonProperty("_", "string", I18n.get("pendulum.mcp.tool.no_params")))));

        // ---- Visual ----
        tools.add(makeTool("gui/screenshot",
                I18n.get("pendulum.mcp.tool.screenshot"),
                jsonSchema("object",
                        jsonProperty("path", "string", I18n.get("pendulum.mcp.tool.screenshot.param.path"), false))));

        // ---- Simulate Input ----
        tools.add(makeTool("simulate/click",
                I18n.get("pendulum.mcp.tool.click"),
                jsonSchema("object",
                        jsonProperty("x", "integer", I18n.get("pendulum.mcp.tool.click.param.x")),
                        jsonProperty("y", "integer", I18n.get("pendulum.mcp.tool.click.param.y")),
                        jsonProperty("button", "string", I18n.get("pendulum.mcp.tool.click.param.button"), false))));

        // ---- GUI / Screen Interaction ----
        tools.add(makeTool("gui/clickButton",
                I18n.get("pendulum.mcp.tool.click_button"),
                jsonSchema("object",
                        jsonProperty("target", "string", I18n.get("pendulum.mcp.tool.click_button.param.target")))));

        tools.add(makeTool("gui/hover",
                I18n.get("pendulum.mcp.tool.hover"),
                jsonSchema("object",
                        jsonProperty("x", "integer", I18n.get("pendulum.mcp.tool.hover.param.x")),
                        jsonProperty("y", "integer", I18n.get("pendulum.mcp.tool.hover.param.y")))));

        tools.add(makeTool("gui/setText",
                I18n.get("pendulum.mcp.tool.set_text"),
                jsonSchema("object",
                        jsonProperty("text", "string", I18n.get("pendulum.mcp.tool.set_text.param.text")),
                        jsonProperty("index", "integer", I18n.get("pendulum.mcp.tool.set_text.param.index"), false))));

        tools.add(makeTool("gui/enumerateWidgets",
                I18n.get("pendulum.mcp.tool.enumerate_widgets"),
                jsonSchema("object",
                        jsonProperty("filter", "string", I18n.get("pendulum.mcp.tool.enumerate_widgets.param.filter"), false),
                        jsonProperty("visibleOnly", "boolean", I18n.get("pendulum.mcp.tool.enumerate_widgets.param.visible_only"), false))));

        tools.add(makeTool("gui/guiElements",
                I18n.get("pendulum.mcp.tool.gui_elements"),
                jsonSchema("object", jsonProperty("_", "string", I18n.get("pendulum.mcp.tool.no_params")))));

        tools.add(makeTool("gui/clickInRow",
                I18n.get("pendulum.mcp.tool.click_in_row"),
                jsonSchema("object",
                        jsonProperty("row", "string", I18n.get("pendulum.mcp.tool.click_in_row.param.row")),
                        jsonProperty("button", "string", I18n.get("pendulum.mcp.tool.click_in_row.param.button")),
                        jsonProperty("mouse", "string", I18n.get("pendulum.mcp.tool.click_in_row.param.mouse"), false))));

        tools.add(makeTool("simulate/pressKey",
                I18n.get("pendulum.mcp.tool.press_key"),
                jsonSchema("object",
                        jsonProperty("key", "string", I18n.get("pendulum.mcp.tool.press_key.param.key")),
                        jsonProperty("holdSeconds", "number", I18n.get("pendulum.mcp.tool.press_key.param.hold"), false),
                        jsonProperty("times", "integer", I18n.get("pendulum.mcp.tool.press_key.param.times"), false))));

        tools.add(makeTool("simulate/keySequence",
                I18n.get("pendulum.mcp.tool.key_sequence"),
                jsonSchema("object",
                        jsonProperty("keys", "string", I18n.get("pendulum.mcp.tool.key_sequence.param.keys")),
                        jsonProperty("delayMs", "integer", I18n.get("pendulum.mcp.tool.key_sequence.param.delay"), false))));

        tools.add(makeTool("simulate/typeText",
                I18n.get("pendulum.mcp.tool.type_text"),
                jsonSchema("object",
                        jsonProperty("text", "string", I18n.get("pendulum.mcp.tool.type_text.param.text")),
                        jsonProperty("pressEnter", "boolean", I18n.get("pendulum.mcp.tool.type_text.param.enter"), false))));

        tools.add(makeTool("simulate/pasteText",
                I18n.get("pendulum.mcp.tool.paste_text"),
                jsonSchema("object",
                        jsonProperty("text", "string", I18n.get("pendulum.mcp.tool.paste_text.param.text")),
                        jsonProperty("pressEnter", "boolean", I18n.get("pendulum.mcp.tool.paste_text.param.enter"), false))));

        tools.add(makeTool("simulate/scroll",
                I18n.get("pendulum.mcp.tool.scroll"),
                jsonSchema("object",
                        jsonProperty("clicks", "integer", I18n.get("pendulum.mcp.tool.scroll.param.clicks")),
                        jsonProperty("x", "integer", I18n.get("pendulum.mcp.tool.scroll.param.x"), false),
                        jsonProperty("y", "integer", I18n.get("pendulum.mcp.tool.scroll.param.y"), false))));

        tools.add(makeTool("simulate/holdKey",
                I18n.get("pendulum.mcp.tool.hold_key"),
                jsonSchema("object",
                        jsonProperty("key", "string", I18n.get("pendulum.mcp.tool.hold_key.param.key")),
                        jsonProperty("state", "string", I18n.get("pendulum.mcp.tool.hold_key.param.state")),
                        jsonProperty("seconds", "number", I18n.get("pendulum.mcp.tool.hold_key.param.seconds"), false))));

        tools.add(makeTool("simulate/hotkey",
                I18n.get("pendulum.mcp.tool.hotkey"),
                jsonSchema("object",
                        jsonProperty("keys", "string", I18n.get("pendulum.mcp.tool.hotkey.param.keys")))));

        tools.add(makeTool("simulate/mouseDrag",
                I18n.get("pendulum.mcp.tool.mouse_drag"),
                jsonSchema("object",
                        jsonProperty("xStart", "integer", I18n.get("pendulum.mcp.tool.mouse_drag.param.x1")),
                        jsonProperty("yStart", "integer", I18n.get("pendulum.mcp.tool.mouse_drag.param.y1")),
                        jsonProperty("xEnd", "integer", I18n.get("pendulum.mcp.tool.mouse_drag.param.x2")),
                        jsonProperty("yEnd", "integer", I18n.get("pendulum.mcp.tool.mouse_drag.param.y2")),
                        jsonProperty("button", "string", I18n.get("pendulum.mcp.tool.click.param.button"), false))));

        tools.add(makeTool("simulate/callScreenMethod",
                I18n.get("pendulum.mcp.tool.call_screen_method"),
                jsonSchema("object",
                        jsonProperty("method", "string", I18n.get("pendulum.mcp.tool.call_screen_method.param.method")))));

        tools.add(makeTool("simulate/selectListItem",
                I18n.get("pendulum.mcp.tool.select_list_item"),
                jsonSchema("object",
                        jsonProperty("text", "string", I18n.get("pendulum.mcp.tool.select_list_item.param.text")))));

        tools.add(makeTool("window/raise",
                I18n.get("pendulum.mcp.tool.window_raise"),
                jsonSchema("object",
                        jsonProperty("auto", "boolean", I18n.get("pendulum.mcp.tool.window_raise.param.auto"), false))));

        // ---- Utility ----
        tools.add(makeTool("wait",
                I18n.get("pendulum.mcp.tool.wait"),
                jsonSchema("object",
                        jsonProperty("seconds", "number", I18n.get("pendulum.mcp.tool.wait.param.seconds"), false))));

        // ---- Video Frame Capture (experimental) ----
        tools.add(makeTool("video/start",
                I18n.get("pendulum.mcp.tool.video_start"),
                jsonSchema("object", jsonProperty("_", "string", I18n.get("pendulum.mcp.tool.no_params")))));

        tools.add(makeTool("video/stop",
                I18n.get("pendulum.mcp.tool.video_stop"),
                jsonSchema("object", jsonProperty("_", "string", I18n.get("pendulum.mcp.tool.no_params")))));

        tools.add(makeTool("video/frame",
                I18n.get("pendulum.mcp.tool.video_frame"),
                jsonSchema("object", jsonProperty("_", "string", I18n.get("pendulum.mcp.tool.no_params")))));

        JsonObject result = new JsonObject();
        result.add("tools", tools);
        return jsonRpcResult(id, result);
    }

    private String handleToolsCall(Object id, JsonObject req) {
        JsonObject params = req.has("params") ? req.getAsJsonObject("params") : new JsonObject();
        String toolName = params.has("name") ? params.get("name").getAsString() : "";
        JsonObject arguments = params.has("arguments") ? params.getAsJsonObject("arguments") : new JsonObject();
        String traceId = "trace-" + System.currentTimeMillis() + "-" + (int)(Math.random()*10000);

        long startMs = System.currentTimeMillis();
        boolean isError = false;
        String resultPreview = null;
        try {
            JsonArray content = new JsonArray();
            switch (toolName) {
                case "script/eval": {
                    String code = arguments.has("code") ? arguments.get("code").getAsString() : "";
                    if (code.isEmpty()) {
                        content.add(textContent("Error: 'code' parameter is required."));
                    } else {
                        synchronized (McpServer.class) {
                            CompletableFuture<String> resultFuture = new CompletableFuture<>();
                            ScriptEngine.getInstance().execWithCallback(code, resultFuture);
                            try {
                                String result = resultFuture.get(120, java.util.concurrent.TimeUnit.SECONDS);
                                content.add(textContent("[trace:" + traceId + "] " + result));
                            } catch (Exception e) {
                                content.add(textContent("Timeout or error: " + e.getMessage()));
                            }
                        }
                    }
                    break;
                }
                case "script/evalAsync": {
                    String code = arguments.has("code") ? arguments.get("code").getAsString() : "";
                    if (code.isEmpty()) {
                        content.add(textContent("Error: 'code' parameter is required."));
                    } else {
                        ScriptEngine.getInstance().execWithCallback(code, new CompletableFuture<>());
                        content.add(textContent("Script submitted. Use status to check. trace: " + traceId));
                    }
                    break;
                }
                case "script/status": {
                    boolean running = ScriptEngine.getInstance().isRunning();
                    String result = ScriptEngine.getInstance().lastEvalResult;
                    JsonObject s = new JsonObject();
                    s.addProperty("running", running);
                    if (result != null) s.addProperty("lastResult", result);
                    content.add(textContent(GSON.toJson(s)));
                    break;
                }
                case "script/abort": {
                    ScriptEngine.getInstance().abort();
                    content.add(textContent("Script aborted."));
                    break;
                }
                case "health": {
                    JsonObject h = new JsonObject();
                    h.addProperty("scriptRunning", ScriptEngine.getInstance().isRunning());
                    h.addProperty("mcpServer", this.isRunning());
                    h.addProperty("baritone", BaritoneHelper.isLoaded());
                    try {
                        String test = takeScreenshotB64();
                        h.addProperty("screenshot", test != null && test.length() > 100);
                    } catch (Exception e) {
                        h.addProperty("screenshot", false);
                        h.addProperty("screenshotError", e.getMessage());
                    }
                    h.addProperty("input", "Minecraft's own mouse/keyboard handlers: no window focus needed, OS cursor untouched");
                    h.addProperty("coordinates", "GUI coordinates (as in gui/enumerateWidgets) = screenshot pixels / guiScale");
                    h.addProperty("guiScale", ScriptEngine.submitToGameThread(() -> Minecraft.getInstance().getWindow().getGuiScale()));
                    content.add(textContent(GSON.toJson(h)));
                    break;
                }
                case "gui/screenshot": {
                    String b64 = takeScreenshotB64();
                    if (b64 == null) {
                        content.add(textContent("Failed to capture screenshot."));
                    } else {
                        // Always return base64 image
                        content.add(imageContent(b64, "image/png"));
                        double scale = ScriptEngine.submitToGameThread(() -> Minecraft.getInstance().getWindow().getGuiScale());
                        content.add(textContent("{\"guiScale\":" + scale + ",\"note\":\"Click, hover and scroll take GUI coordinates: screenshot pixel / guiScale.\"}"));
                        // Optionally save to disk
                        String path = arguments.has("path") ? arguments.get("path").getAsString() : null;
                        if (path != null && !path.isEmpty()) {
                            Path fp = Paths.get(path);
                            Files.createDirectories(fp.getParent());
                            byte[] pngBytes = Base64.getDecoder().decode(b64);
                            Files.write(fp, pngBytes);
                            content.add(textContent("{\"saved\":\"" + fp.toAbsolutePath().toString().replace("\\", "\\\\") + "\",\"size\":" + pngBytes.length + "}"));
                        }
                    }
                    break;
                }
                case "simulate/click": {
                    int x = arguments.has("x") ? arguments.get("x").getAsInt() : 0;
                    int y = arguments.has("y") ? arguments.get("y").getAsInt() : 0;
                    String btn = arguments.has("button") ? arguments.get("button").getAsString() : "left";
                    int button = btn.equals("right") ? 1 : btn.equals("middle") ? 2 : 0;
                    ScreenInputHelper.clickAt(x, y, button);
                    content.add(textContent("Clicked (" + x + "," + y + ") " + btn));
                    break;
                }
                case "gui/clickButton": {
                    String target = arguments.has("target") ? arguments.get("target").getAsString() : "";
                    if (target.isEmpty()) {
                        content.add(textContent("Error: 'target' is required."));
                    } else {
                        String r = ScriptEngine.submitToGameThread(() -> clickWidgetByText(target));
                        content.add(textContent(r));
                    }
                    break;
                }
                case "gui/hover": {
                    int x = arguments.has("x") ? arguments.get("x").getAsInt() : 0;
                    int y = arguments.has("y") ? arguments.get("y").getAsInt() : 0;
                    ScreenInputHelper.moveCursor(x, y);
                    // Hovered slot and widget hover state update during rendering: let a few frames pass.
                    try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                    content.add(textContent(ScriptEngine.submitToGameThread(() -> describeHover(x, y))));
                    break;
                }
                case "gui/setText": {
                    String text = arguments.has("text") ? arguments.get("text").getAsString() : "";
                    int index = arguments.has("index") ? arguments.get("index").getAsInt() : -1;
                    content.add(textContent(ScriptEngine.submitToGameThread(() -> setTextFieldValue(text, index))));
                    break;
                }
                case "gui/enumerateWidgets": {
                    String filter = arguments.has("filter") ? arguments.get("filter").getAsString() : null;
                    boolean visibleOnly = arguments.has("visibleOnly") && arguments.get("visibleOnly").getAsBoolean();
                    String json = ScriptEngine.submitToGameThread(() -> enumerateAllWidgetsJson(filter, visibleOnly));
                    content.add(textContent(json != null ? json : "No GUI open."));
                    break;
                }
                case "gui/clickInRow": {
                    String row = arguments.has("row") ? arguments.get("row").getAsString() : "";
                    String button = arguments.has("button") ? arguments.get("button").getAsString() : "";
                    if (row.isEmpty() || button.isEmpty()) {
                        content.add(textContent("Error: 'row' and 'button' are required."));
                    } else {
                        String btn = arguments.has("mouse") ? arguments.get("mouse").getAsString() : "left";
                        int mouseButton = btn.equals("right") ? 1 : btn.equals("middle") ? 2 : 0;
                        PreparedClick prep = ScriptEngine.submitToGameThread(() -> prepareClickInRow(row, button));
                        if (prep.error != null) {
                            content.add(textContent(prep.error));
                        } else {
                            // Row widget positions only update when the list renders after scrolling
                            // (off-screen rows sit at stale 0,0), so click on a later submit.
                            try { Thread.sleep(120); } catch (InterruptedException ignored) {}
                            String res = ScriptEngine.submitToGameThread(() -> clickPrepared(prep, mouseButton));
                            content.add(textContent(res));
                        }
                    }
                    break;
                }
                case "gui/guiElements": {
                    String json = ScriptEngine.submitToGameThread(McpServer::getGuiElementsJson);
                    content.add(textContent(json != null ? json : "No GUI open."));
                    break;
                }
                case "simulate/pressKey": {
                    String key = arguments.has("key") ? arguments.get("key").getAsString() : "";
                    float hold = arguments.has("holdSeconds") ? arguments.get("holdSeconds").getAsFloat() : 0f;
                    if (key.isEmpty()) {
                        content.add(textContent("Error: 'key' is required."));
                    } else {
                        int times = arguments.has("times") ? Math.max(1, Math.min(200, arguments.get("times").getAsInt())) : 1;
                        for (int n = 0; n < times; n++) ScreenInputHelper.pressKey(key, hold);
                        content.add(textContent("Pressed " + key + (hold > 0 ? " for " + hold + "s" : "")));
                    }
                    break;
                }
                case "simulate/typeText": {
                    String text = arguments.has("text") ? arguments.get("text").getAsString() : "";
                    boolean enter = arguments.has("pressEnter") && arguments.get("pressEnter").getAsBoolean();
                    if (text.isEmpty()) {
                        content.add(textContent("Error: 'text' is required."));
                    } else {
                        ScreenInputHelper.typeText(text);
                        if (enter) { try { Thread.sleep(50); } catch (InterruptedException ignored) {} ScreenInputHelper.pressKey("ENTER", 0f); }
                        content.add(textContent("Typed " + text.length() + " chars" + (enter ? " + Enter" : "")));
                    }
                    break;
                }
                case "simulate/pasteText": {
                    String text = arguments.has("text") ? arguments.get("text").getAsString() : "";
                    boolean enter = arguments.has("pressEnter") && arguments.get("pressEnter").getAsBoolean();
                    if (text.isEmpty()) {
                        content.add(textContent("Error: 'text' is required."));
                    } else {
                        ScreenInputHelper.typeText(text);
                        if (enter) { try { Thread.sleep(50); } catch (InterruptedException ignored) {} ScreenInputHelper.pressKey("ENTER", 0f); }
                        content.add(textContent("Pasted " + text.length() + " chars" + (enter ? " + Enter" : "")));
                    }
                    break;
                }
                case "simulate/scroll": {
                    int clicks = arguments.has("clicks") ? arguments.get("clicks").getAsInt() : 0;
                    if (arguments.has("x") && arguments.has("y"))
                        ScreenInputHelper.moveCursor(arguments.get("x").getAsInt(), arguments.get("y").getAsInt());
                    ScreenInputHelper.scroll(clicks);
                    content.add(textContent("Scrolled " + clicks));
                    break;
                }
                case "simulate/keySequence": {
                    String keys = arguments.has("keys") ? arguments.get("keys").getAsString().trim() : "";
                    int delay = arguments.has("delayMs") ? Math.max(0, Math.min(1000, arguments.get("delayMs").getAsInt())) : 20;
                    if (keys.isEmpty()) {
                        content.add(textContent("Error: 'keys' is required."));
                        break;
                    }
                    int pressed = 0;
                    StringBuilder log = new StringBuilder();
                    for (String token : keys.split("[\\s,]+")) {
                        if (token.isEmpty()) continue;
                        int times = 1;
                        int star = token.lastIndexOf('*');
                        if (star > 0) {
                            try { times = Math.max(1, Math.min(200, Integer.parseInt(token.substring(star + 1)))); }
                            catch (NumberFormatException e) { content.add(textContent("Error: bad repeat in '" + token + "'")); break; }
                            token = token.substring(0, star);
                        }
                        String[] combo = token.split("\\+");
                        for (int n = 0; n < times; n++) {
                            if (combo.length > 1) {
                                String edited = ScriptEngine.submitToGameThread(() -> textFieldShortcut(combo));
                                if (edited == null) {
                                    for (String k : combo) ScreenInputHelper.injectKey(k.trim(), 1);
                                    for (int i = combo.length - 1; i >= 0; i--) ScreenInputHelper.injectKey(combo[i].trim(), 0);
                                }
                            } else if (token.length() == 1) {
                                // A single character: type it, so text fields receive it (keyPress alone
                                // never inserts text); screens that react to the key still get the key event.
                                ScreenInputHelper.typeText(token);
                            } else {
                                ScreenInputHelper.pressKey(token, 0f);
                            }
                            pressed++;
                            if (delay > 0) try { Thread.sleep(delay); } catch (InterruptedException ignored) {}
                        }
                        log.append(token).append(times > 1 ? "*" + times : "").append(' ');
                    }
                    content.add(textContent("{\"pressed\":" + pressed + ",\"sequence\":\"" + log.toString().trim() + "\"}"));
                    break;
                }
                case "simulate/holdKey": {
                    String key = arguments.has("key") ? arguments.get("key").getAsString().trim() : "";
                    String state = arguments.has("state") ? arguments.get("state").getAsString().trim().toLowerCase() : "down";
                    float seconds = arguments.has("seconds") ? Math.max(0f, Math.min(60f, arguments.get("seconds").getAsFloat())) : 0f;
                    if (key.equalsIgnoreCase("all")) {
                        int n = ScreenInputHelper.releaseAllKeys();
                        content.add(textContent("{\"released\":" + n + ",\"held\":" + VirtualKeys.held() + "}"));
                        break;
                    }
                    int code = ScreenInputHelper.keyCode(key);
                    if (code < 0) {
                        content.add(textContent("Error: unknown key '" + key + "'."));
                        break;
                    }
                    if (!state.equals("down") && !state.equals("up")) {
                        content.add(textContent("Error: 'state' must be 'down' or 'up'."));
                        break;
                    }
                    if (state.equals("up")) {
                        ScreenInputHelper.injectKey(key, 0);
                    } else if (seconds > 0) {
                        ScreenInputHelper.pressKey(key, seconds);
                    } else {
                        ScreenInputHelper.injectKey(key, 1);
                    }
                    content.add(textContent("{\"key\":\"" + key + "\",\"state\":\"" + (state.equals("down") && seconds > 0 ? "pressed for " + seconds + "s" : state)
                            + "\",\"held\":" + VirtualKeys.held() + "}"));
                    break;
                }
                case "simulate/hotkey": {
                    String keys = arguments.has("keys") ? arguments.get("keys").getAsString() : "";
                    if (keys.isEmpty()) {
                        content.add(textContent("Error: 'keys' is required."));
                    } else {
                        String[] parts = keys.split(",");
                        String edited = ScriptEngine.submitToGameThread(() -> textFieldShortcut(parts));
                        if (edited != null) {
                            content.add(textContent(edited));
                            break;
                        }
                        for (String k : parts) ScreenInputHelper.injectKey(k.trim(), 1);
                        try { Thread.sleep(50); } catch (InterruptedException ignored) {}
                        for (int i = parts.length - 1; i >= 0; i--) ScreenInputHelper.injectKey(parts[i].trim(), 0);
                        content.add(textContent("Hotkey: " + keys));
                    }
                    break;
                }
                case "simulate/mouseDrag": {
                    int x1 = arguments.has("xStart") ? arguments.get("xStart").getAsInt() : 0;
                    int y1 = arguments.has("yStart") ? arguments.get("yStart").getAsInt() : 0;
                    int x2 = arguments.has("xEnd") ? arguments.get("xEnd").getAsInt() : 0;
                    int y2 = arguments.has("yEnd") ? arguments.get("yEnd").getAsInt() : 0;
                    String btn = arguments.has("button") ? arguments.get("button").getAsString() : "left";
                    int button = btn.equals("right") ? 1 : btn.equals("middle") ? 2 : 0;
                    ScreenInputHelper.mouseDrag(x1, y1, x2, y2, button);
                    content.add(textContent("Dragged (" + x1 + "," + y1 + ")→(" + x2 + "," + y2 + ")"));
                    break;
                }
                case "simulate/callScreenMethod": {
                    String methodName = arguments.has("method") ? arguments.get("method").getAsString() : "";
                    if (methodName.isEmpty()) {
                        content.add(textContent("Error: 'method' is required."));
                    } else {
                        String res = ScriptEngine.submitToGameThread(() -> callScreenMethod(methodName));
                        content.add(textContent(res));
                    }
                    break;
                }
                case "simulate/selectListItem": {
                    String itemText = arguments.has("text") ? arguments.get("text").getAsString() : "";
                    if (itemText.isEmpty()) {
                        content.add(textContent("Error: 'text' is required."));
                    } else {
                        String res = ScriptEngine.submitToGameThread(() -> selectListItem(itemText));
                        content.add(textContent(res));
                    }
                    break;
                }
                case "window/raise": {
                    var entry = com.iafenvoy.pendulum.config.PendulumConfig.INSTANCE.raiseWindow;
                    if (arguments.has("auto")) {
                        entry.setValue(arguments.get("auto").getAsBoolean());
                        com.iafenvoy.pendulum.config.PendulumConfig.INSTANCE.save();
                    }
                    com.iafenvoy.pendulum.util.FocusGuard.requestRaise();
                    content.add(textContent("{\"raised\":true,\"auto\":" + entry.getValue() + "}"));
                    break;
                }
                case "wait": {
                    double seconds = arguments.has("seconds") ? arguments.get("seconds").getAsDouble() : 1.0;
                    try { Thread.sleep((long)(seconds * 1000)); } catch (InterruptedException ignored) {}
                    content.add(textContent("Waited " + seconds + "s."));
                    break;
                }
                case "video/start": {
                    videoCaptureActive = true;
                    videoFrameCounter = 0;
                    videoFrameCache = null;
                    content.add(textContent("Video capture started (~10fps)."));
                    break;
                }
                case "video/stop": {
                    videoCaptureActive = false;
                    videoFrameCache = null;
                    content.add(textContent("Video capture stopped."));
                    break;
                }
                case "video/frame": {
                    if (!videoCaptureActive) {
                        content.add(textContent("{\"error\":\"video capture not active\"}"));
                    } else {
                        String b64 = getVideoFrame();
                        if (b64.startsWith("{\"error\"")) {
                            content.add(textContent(b64));
                        } else {
                            content.add(imageContent(b64, "image/png"));
                        }
                    }
                    break;
                }
                default:
                    content.add(textContent("Unknown tool: " + toolName));
            }
            JsonObject result = new JsonObject();
            result.add("content", content);
            resultPreview = GSON.toJson(result);
            if (resultPreview != null && resultPreview.length() > 500)
                resultPreview = resultPreview.substring(0, 500) + "...(truncated)";
            return jsonRpcResult(id, result);
        } catch (Exception e) {
            isError = true;
            resultPreview = e.getMessage();
            LOGGER.error("MCP tools/call error", e);
            return jsonRpcError(id, -32603, "Tool execution error: " + e.getMessage());
        } finally {
            long durationMs = System.currentTimeMillis() - startMs;
            logCall(toolName, arguments, resultPreview, isError, durationMs);
        }
    }

    // ---- Call Logging (JSON Lines, replaces SSE + Web panel) ----

    /**
     * Log an MCP tool call to pendulum/logs/mcp_calls.jsonl.
     * Format: one JSON object per line: {timestamp, tool, duration_ms, error, params?, result_preview?}
     * For post-hoc review of AI agent activity.
     */
    private static void logCall(String toolName, JsonObject arguments, String resultPreview, boolean isError, long durationMs) {
        try {
            Files.createDirectories(LOG_DIR);
            Path logFile = LOG_DIR.resolve("mcp_calls.jsonl");

            JsonObject entry = new JsonObject();
            entry.addProperty("timestamp", TS_FMT.format(Instant.now()));
            entry.addProperty("tool", toolName);
            entry.addProperty("duration_ms", durationMs);
            entry.addProperty("error", isError);
            if (arguments != null && arguments.size() > 0) {
                String paramsStr = GSON.toJson(arguments);
                if (paramsStr.length() > 500) paramsStr = paramsStr.substring(0, 500) + "...(truncated)";
                entry.addProperty("params", paramsStr);
            }
            if (resultPreview != null) {
                String preview = resultPreview.length() > 500 ? resultPreview.substring(0, 500) + "...(truncated)" : resultPreview;
                entry.addProperty("result_preview", preview);
            }

            String line = GSON.toJson(entry) + "\n";
            synchronized (logLock) {
                Files.writeString(logFile, line,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to write MCP call log: {}", e.getMessage());
        }
    }

    // ---- Video Frame Capture (experimental, use sparingly) ----

    /**
     * Called from the Fabric/Forge client tick event when video capture is active.
     * Captures a screenshot every VIDEO_FRAME_SKIP frames (~10fps @ 60fps).
     */
    public static void onClientTick() {
        com.iafenvoy.pendulum.util.FocusGuard.tick();
        if (!videoCaptureActive) return;
        videoFrameCounter++;
        if (videoFrameCounter % VIDEO_FRAME_SKIP != 0) return;

        try {
            byte[] frame = takeScreenshotB64Raw();
            if (frame != null) {
                videoFrameCache = frame;
                videoFrameTime = System.currentTimeMillis();
            }
        } catch (Exception e) {
            LOGGER.warn("Video frame capture failed: {}", e.getMessage());
        }
    }

    public static boolean isVideoCaptureActive() {
        return videoCaptureActive;
    }

    private static String getVideoFrame() {
        byte[] cached = videoFrameCache;
        if (cached == null || System.currentTimeMillis() - videoFrameTime > 5000) {
            return "{\"error\":\"no recent frame available, is video capture active?\"}";
        }
        // Return raw base64 — the caller (imageContent) already wraps it in a data URI
        return Base64.getEncoder().encodeToString(cached);
    }

    // ---- External endpoint helpers ----

    /** Screenshot without grid overlay (for video frames — grid is added later if needed) */
    private static byte[] takeScreenshotB64Raw() {
        File tmp = null;
        try {
            Minecraft mc = Minecraft.getInstance();
            int w = mc.getWindow().getWidth();
            int h = mc.getWindow().getHeight();
            NativeImage img = new NativeImage(w, h, false);
            mc.getMainRenderTarget().bindRead();
            img.downloadTexture(0, false);
            img.flipY();
            tmp = File.createTempFile("pendulum_ss", ".png");
            img.writeToFile(tmp);
            img.close();
            return Files.readAllBytes(tmp.toPath());
        } catch (Exception e) {
            LOGGER.warn("Screenshot raw failed: {}", e.getMessage());
            return null;
        } finally {
            if (tmp != null) tmp.delete();
        }
    }

    private static String takeScreenshotB64() {
        // Window and framebuffer state are render-thread only (same rule as input injection).
        return ScriptEngine.submitToGameThread(McpServer::captureScreenshotB64);
    }

    private static String captureScreenshotB64() {
        try {
            Minecraft mc = Minecraft.getInstance();
            int w = mc.getWindow().getWidth();
            int h = mc.getWindow().getHeight();
            if (w <= 0 || h <= 0) return null;

            // Capture on the game thread so GPU framebuffer read works.
            // Falls back to AWT Robot only if the game thread itself can't read
            // the framebuffer (e.g. window minimized).
            byte[] pngBytes = ScriptEngine.submitToGameThread(() -> {
                File localTmp = null;
                try {
                    // 1) GPU framebuffer (preferred — only captures Minecraft window)
                    try {
                        NativeImage img = new NativeImage(w, h, false);
                        mc.getMainRenderTarget().bindRead();
                        img.downloadTexture(0, false);
                        img.flipY();
                        localTmp = File.createTempFile("pendulum_ss", ".png");
                        img.writeToFile(localTmp);
                        img.close();
                        return Files.readAllBytes(localTmp.toPath());
                    } catch (Exception e) {
                        LOGGER.warn("GPU screenshot failed, trying AWT Robot fallback: {}", e.getMessage());
                    }

                    // 2) AWT Robot fallback (window minimized / headless)
                    try {
                        java.awt.Robot robot = new java.awt.Robot();
                        java.awt.Rectangle bounds = new java.awt.Rectangle(
                                mc.getWindow().getX(), mc.getWindow().getY(), w, h);
                        java.awt.image.BufferedImage awtImg = robot.createScreenCapture(bounds);
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        ImageIO.write(awtImg, "png", baos);
                        byte[] bytes = baos.toByteArray();
                        LOGGER.info("AWT Robot screenshot captured {} bytes", bytes.length);
                        return bytes;
                    } catch (Exception e2) {
                        LOGGER.error("AWT Robot fallback also failed: {}", e2.getMessage());
                        return null;
                    }
                } finally {
                    if (localTmp != null) localTmp.delete();
                }
            });

            if (pngBytes == null || pngBytes.length < 100) return null;

            // Add coordinate grid overlay (CPU-only, safe on any thread)
            pngBytes = addCoordinateGrid(pngBytes, w, h);
            return Base64.getEncoder().encodeToString(pngBytes);
        } catch (Exception e) {
            LOGGER.error("Screenshot failed", e);
            return null;
        }
    }

    /**
     * Overlay a coordinate grid on the screenshot PNG.
     * Draws grid lines every 100px with small labels, plus edge rulers.
     */
    private static byte[] addCoordinateGrid(byte[] pngBytes, int width, int height) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(pngBytes));
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            int gridSpacing = 100;
            Color gridColor = new Color(255, 255, 255, 40);      // semi-transparent white
            Color labelColor = new Color(255, 255, 100, 180);     // bright yellow
            Color rulerBg = new Color(0, 0, 0, 100);              // dark translucent
            Font font = new Font("Monospaced", Font.PLAIN, 10);
            g.setFont(font);

            // Grid lines
            g.setColor(gridColor);
            for (int x = gridSpacing; x < width; x += gridSpacing) {
                g.drawLine(x, 0, x, height);
            }
            for (int y = gridSpacing; y < height; y += gridSpacing) {
                g.drawLine(0, y, width, y);
            }

            // Axis labels along top and left edges
            for (int x = gridSpacing; x < width; x += gridSpacing) {
                String label = String.valueOf(x);
                int labelW = g.getFontMetrics().stringWidth(label);
                g.setColor(rulerBg);
                g.fillRect(x - labelW / 2 - 2, 0, labelW + 4, 12);
                g.setColor(labelColor);
                g.drawString(label, x - labelW / 2, 10);
            }
            for (int y = gridSpacing; y < height; y += gridSpacing) {
                String label = String.valueOf(y);
                g.setColor(rulerBg);
                g.fillRect(0, y - 6, g.getFontMetrics().stringWidth(label) + 6, 12);
                g.setColor(labelColor);
                g.drawString(label, 3, y + 3);
            }

            // Corner label
            g.setColor(rulerBg);
            g.fillRect(0, 0, 35, 12);
            g.setColor(labelColor);
            g.drawString(width + "x" + height, 3, 10);

            g.dispose();

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(img, "png", baos);
            return baos.toByteArray();
        } catch (Exception e) {
            LOGGER.warn("Failed to add coordinate grid to screenshot: {}", e.getMessage());
            return pngBytes; // Return unadorned screenshot as fallback
        }
    }

    /**
     * Recursively enumerate all GUI widgets as JSON.
     */
    private static String enumerateAllWidgetsJson(String filter, boolean visibleOnly) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == null) return "[]";
            String needle = filter == null || filter.isBlank() ? null : filter.toLowerCase();
            JsonArray arr = new JsonArray();
            for (var child : mc.screen.children()) {
                JsonObject built = buildWidgetJson(child, true, needle, visibleOnly);
                if (built != null) arr.add(built);
            }
            return GSON.toJson(arr);
        } catch (Exception e) {
            LOGGER.error("Failed to enumerate widgets", e);
            return null;
        }
    }

    private static JsonObject buildWidgetJson(Object widget, boolean recurse, String needle, boolean visibleOnly) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", widget.getClass().getSimpleName());
        String widgetText = "";

        if (widget instanceof AbstractWidget w) {
            obj.addProperty("x", w.getX());
            obj.addProperty("y", w.getY());
            obj.addProperty("width", w.getWidth());
            obj.addProperty("height", w.getHeight());
            obj.addProperty("centerX", w.getX() + w.getWidth() / 2);
            obj.addProperty("centerY", w.getY() + w.getHeight() / 2);
            net.minecraft.network.chat.Component msg = w.getMessage();
            widgetText = msg.getString();
            obj.addProperty("text", widgetText);
            obj.addProperty("active", w.active);
            obj.addProperty("focused", w.isFocused());
        }

        if (widget instanceof net.minecraft.client.gui.components.AbstractSelectionList<?> sel) {
            // Rows are not widgets: report their text and where they are drawn, plus any buttons
            // inside a row (Key Binds: the key button and Reset). Positions are GUI coordinates;
            // only rows with "visible": true can be clicked, scroll (or selectListItem) first.
            var area = sel.getRectangle();
            obj.addProperty("x", area.left());
            obj.addProperty("y", area.top());
            obj.addProperty("width", area.width());
            obj.addProperty("height", area.height());
            obj.addProperty("centerX", area.left() + area.width() / 2);
            obj.addProperty("centerY", area.top() + area.height() / 2);
            JsonArray rows = new JsonArray();
            java.util.List<?> entries = sel.children();
            int left = sel.getRowLeft(), width = sel.getRowWidth();
            int h = com.iafenvoy.pendulum.util.ListEntries.itemHeight(sel);
            for (int i = 0; i < entries.size(); i++) {
                Object entry = entries.get(i);
                boolean vis = com.iafenvoy.pendulum.util.ListEntries.visible(sel, i);
                if (visibleOnly && !vis) continue;
                String rowText = com.iafenvoy.pendulum.util.ListEntries.text(entry);
                if (needle != null && !rowText.toLowerCase().contains(needle)) continue;
                int rowTop = com.iafenvoy.pendulum.util.ListEntries.rowTop(sel, i);
                JsonObject row = new JsonObject();
                row.addProperty("index", i);
                row.addProperty("text", rowText);
                row.addProperty("x", left);
                row.addProperty("y", rowTop);
                row.addProperty("width", width);
                row.addProperty("height", h);
                row.addProperty("centerX", left + width / 2);
                row.addProperty("centerY", rowTop + h / 2);
                row.addProperty("visible", vis);
                if (vis && entry instanceof net.minecraft.client.gui.components.events.ContainerEventHandler c) {
                    // The buttons belong to the kept row, so they are not filtered themselves.
                    JsonArray inner = new JsonArray();
                    for (Object w : c.children()) {
                        JsonObject innerObj = buildWidgetJson(w, false, null, visibleOnly);
                        if (innerObj != null) inner.add(innerObj);
                    }
                    if (!inner.isEmpty()) row.add("widgets", inner);
                }
                rows.add(row);
            }
            obj.add("rows", rows);
            if (needle != null && rows.isEmpty()) return null;
            return obj;
        }

        boolean hasKeptChildren = false;
        if (recurse) {
            java.util.List<?> list = com.iafenvoy.pendulum.api.GuiAPI.tryGetChildren(widget);
            if (list != null) {
                JsonArray childArr = new JsonArray();
                for (Object child : list) {
                    JsonObject built = buildWidgetJson(child, true, needle, visibleOnly);
                    if (built != null) childArr.add(built);
                }
                hasKeptChildren = !childArr.isEmpty();
                if (hasKeptChildren) obj.add("children", childArr);
            }
        }

        if (needle != null && !hasKeptChildren && !widgetText.toLowerCase().contains(needle)) return null;
        return obj;
    }

    /** All text fields on the current screen, in widget order (nested ones included). */
    private static void collectTextFields(java.util.List<?> children, java.util.List<Object> out) {
        for (Object child : children) {
            if (child instanceof net.minecraft.client.gui.components.EditBox
                    || child instanceof net.minecraft.client.gui.components.MultiLineEditBox) out.add(child);
            java.util.List<?> sub = com.iafenvoy.pendulum.api.GuiAPI.tryGetChildren(child);
            if (sub != null) collectTextFields(sub, out);
        }
    }

    private static Object focusedTextField() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen == null) return null;
        java.util.List<Object> fields = new java.util.ArrayList<>();
        collectTextFields(mc.screen.children(), fields);
        for (Object f : fields) if (((AbstractWidget) f).isFocused()) return f;
        return null;
    }

    /**
     * Replace a text field's whole content in one call: the focused field, or the index-th field
     * on the screen (0-based) when index >= 0, or the only field if there is just one.
     */
    private static String setTextFieldValue(String text, int index) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen == null) return "{\"error\":\"no screen open\"}";
        java.util.List<Object> fields = new java.util.ArrayList<>();
        collectTextFields(mc.screen.children(), fields);
        Object target = null;
        if (index >= 0) target = index < fields.size() ? fields.get(index) : null;
        else {
            target = focusedTextField();
            if (target == null && fields.size() == 1) target = fields.get(0);
        }
        if (target == null)
            return "{\"error\":\"no text field selected: " + fields.size() + " on screen; click one first or pass index\"}";
        String value;
        if (target instanceof net.minecraft.client.gui.components.EditBox eb) {
            eb.setValue(text);
            value = eb.getValue();
        } else {
            net.minecraft.client.gui.components.MultiLineEditBox mb = (net.minecraft.client.gui.components.MultiLineEditBox) target;
            mb.setValue(text);
            value = mb.getValue();
        }
        JsonObject o = new JsonObject();
        o.addProperty("set", true);
        o.addProperty("index", fields.indexOf(target));
        o.addProperty("value", value);
        if (!value.equals(text)) o.addProperty("note", "the field shortened or filtered the text (length limit or allowed characters)");
        return GSON.toJson(o);
    }

    /**
     * Minecraft reads Ctrl from the physical key state (glfwGetKey), which injected key events
     * cannot change, so ctrl+a/c/v/x would arrive as plain letters. With a text field focused,
     * perform those shortcuts directly. Returns null when not applicable.
     */
    private static String textFieldShortcut(String[] parts) {
        if (parts.length != 2) return null;
        String mod = parts[0].trim().toLowerCase(), key = parts[1].trim().toLowerCase();
        if (!(mod.equals("ctrl") || mod.equals("control") || mod.equals("left_control") || mod.equals("left_ctrl"))) return null;
        if (!(key.equals("a") || key.equals("c") || key.equals("v") || key.equals("x"))) return null;
        if (!(focusedTextField() instanceof net.minecraft.client.gui.components.EditBox eb)) return null;
        var kb = Minecraft.getInstance().keyboardHandler;
        switch (key) {
            case "a" -> {
                //? if >=1.20.2 {
                /*eb.moveCursorToEnd(false);
                *///?} else {
                eb.moveCursorToEnd();
                //?}
                eb.setHighlightPos(0);
            }
            case "c" -> kb.setClipboard(eb.getHighlighted());
            case "x" -> {
                kb.setClipboard(eb.getHighlighted());
                eb.insertText("");
            }
            case "v" -> eb.insertText(kb.getClipboard());
        }
        return "{\"hotkey\":\"ctrl+" + key + "\",\"textField\":true,\"value\":\"" + eb.getValue().replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
    }

    /**
     * Describe what is under the in-game cursor at GUI (x, y): the screen, the widget there and,
     * in container screens, the hovered slot with its item and full tooltip text.
     */
    private static String describeHover(int x, int y) {
        Minecraft mc = Minecraft.getInstance();
        JsonObject o = new JsonObject();
        o.addProperty("x", x);
        o.addProperty("y", y);
        if (mc.screen == null) {
            o.addProperty("screen", (String) null);
            return GSON.toJson(o);
        }
        o.addProperty("screen", mc.screen.getTitle().getString());
        o.addProperty("screenClass", mc.screen.getClass().getSimpleName());

        Object w = findWidgetAt(mc.screen.children(), x, y);
        if (w instanceof AbstractWidget aw) {
            JsonObject wj = new JsonObject();
            wj.addProperty("type", aw.getClass().getSimpleName());
            wj.addProperty("text", aw.getMessage().getString());
            wj.addProperty("active", aw.active);
            o.add("widget", wj);
        }

        if (mc.screen instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?> cs) {
            try {
                java.lang.reflect.Field f = ScreenInputHelper.findField(cs.getClass(), "hoveredSlot", "f_97734_");
                Object slotObj = f != null ? f.get(cs) : null;
                if (slotObj instanceof net.minecraft.world.inventory.Slot slot) {
                    JsonObject sj = new JsonObject();
                    sj.addProperty("index", slot.index);
                    sj.addProperty("containerSlot", slot.getContainerSlot());
                    net.minecraft.world.item.ItemStack stack = slot.getItem();
                    sj.addProperty("empty", stack.isEmpty());
                    if (!stack.isEmpty()) {
                        sj.addProperty("item", net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                        sj.addProperty("count", stack.getCount());
                        sj.addProperty("name", stack.getHoverName().getString());
                        JsonArray lines = new JsonArray();
                        for (net.minecraft.network.chat.Component c : net.minecraft.client.gui.screens.Screen.getTooltipFromItem(mc, stack))
                            lines.add(c.getString());
                        sj.add("tooltip", lines);
                    }
                    o.add("slot", sj);
                }
            } catch (Exception e) {
                o.addProperty("slotError", e.toString());
            }
        }
        return GSON.toJson(o);
    }

    private static Object findWidgetAt(java.util.List<?> children, int x, int y) {
        for (Object child : children) {
            java.util.List<?> sub = com.iafenvoy.pendulum.api.GuiAPI.tryGetChildren(child);
            if (sub != null) {
                Object found = findWidgetAt(sub, x, y);
                if (found != null) return found;
            }
            if (child instanceof AbstractWidget w && w.visible && w.isMouseOver(x, y)) return child;
        }
        return null;
    }

    /**
     * Find a widget by text substring and click its center. Returns JSON result.
     */
    private static String clickWidgetByText(String target) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == null) return "{\"error\":\"no screen\"}";
            Object found = findWidgetByText(mc.screen.children(), target.toLowerCase());
            if (found == null) return "{\"error\":\"widget not found\"}";

            if (found instanceof AbstractWidget w) {
                int cx = w.getX() + w.getWidth() / 2;
                int cy = w.getY() + w.getHeight() / 2;
                new Thread(() -> ScreenInputHelper.clickAt(cx, cy, 0)).start();
                return "{\"clicked\":true,\"widget\":\"" + w.getClass().getSimpleName() + "\",\"x\":" + cx + ",\"y\":" + cy + "}";
            }
            return "{\"error\":\"widget has no position\"}";
        } catch (Exception e) {
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    private static Object findWidgetByText(java.util.List<?> children, String target) {
        for (Object child : children) {
            if (child instanceof AbstractWidget w) {
                net.minecraft.network.chat.Component msg = w.getMessage();
                if (msg.getString().toLowerCase().contains(target)) return child;
            }
            if (child.getClass().getSimpleName().toLowerCase().contains(target)) return child;
            java.util.List<?> sub = com.iafenvoy.pendulum.api.GuiAPI.tryGetChildren(child);
            if (sub != null) {
                Object found = findWidgetByText(sub, target);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static final class RowHit {
        private final net.minecraft.client.gui.components.AbstractSelectionList<?> list;
        private final Object entry;
        private final int index;
        private final AbstractWidget button;
        private final String row;
        private final java.util.List<String> buttons;

        private RowHit(net.minecraft.client.gui.components.AbstractSelectionList<?> list, Object entry, int index,
                       AbstractWidget button, String row, java.util.List<String> buttons) {
            this.list = list;
            this.entry = entry;
            this.index = index;
            this.button = button;
            this.row = row;
            this.buttons = buttons;
        }
    }

    private static final class PreparedClick {
        private final RowHit hit;
        private final String error;

        private PreparedClick(RowHit hit, String error) {
            this.hit = hit;
            this.error = error;
        }
    }

    /**
     * Find a list row and the button in it, and scroll the row into view (game thread).
     * The click itself happens in {@link #clickPrepared} after a render has positioned the
     * row's widgets, which matters for rows that were off screen (stale positions).
     */
    private static PreparedClick prepareClickInRow(String rowText, String buttonText) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == null) return new PreparedClick(null, "{\"error\":\"no screen open\"}");
            java.util.List<String> seen = new java.util.ArrayList<>();
            RowHit hit = findRowWithButton(mc.screen.children(), rowText.toLowerCase(), buttonText.toLowerCase(), seen);
            if (hit == null) {
                StringBuilder sb = new StringBuilder("{\"error\":\"row not found: " + com.iafenvoy.pendulum.util.ListEntries.esc(rowText) + "\",\"rows\":[");
                for (int i = 0; i < Math.min(seen.size(), 40); i++) sb.append(i > 0 ? "," : "").append('"').append(com.iafenvoy.pendulum.util.ListEntries.esc(seen.get(i))).append('"');
                return new PreparedClick(null, sb.append("]}").toString());
            }
            if (hit.button == null) {
                StringBuilder sb = new StringBuilder("{\"error\":\"button not found: " + com.iafenvoy.pendulum.util.ListEntries.esc(buttonText)
                        + " in row " + com.iafenvoy.pendulum.util.ListEntries.esc(hit.row) + "\",\"row\":\"" + com.iafenvoy.pendulum.util.ListEntries.esc(hit.row) + "\",\"buttons\":[");
                for (int i = 0; i < hit.buttons.size(); i++) sb.append(i > 0 ? "," : "").append('"').append(com.iafenvoy.pendulum.util.ListEntries.esc(hit.buttons.get(i))).append('"');
                return new PreparedClick(null, sb.append("]}").toString());
            }
            com.iafenvoy.pendulum.util.ListEntries.scrollTo(hit.list, hit.entry);
            return new PreparedClick(hit, null);
        } catch (Exception e) {
            return new PreparedClick(null, "{\"error\":\"" + com.iafenvoy.pendulum.util.ListEntries.esc(e.getMessage()) + "\"}");
        }
    }

    private static String clickPrepared(PreparedClick prep, int mouseButton) {
        AbstractWidget w = prep.hit.button;
        int cx = w.getX() + w.getWidth() / 2;
        int cy = w.getY() + w.getHeight() / 2;
        String buttonLabel = w.getMessage().getString();
        ScreenInputHelper.clickAt(cx, cy, mouseButton);
        return "{\"clicked\":true,\"row\":\"" + com.iafenvoy.pendulum.util.ListEntries.esc(prep.hit.row) + "\",\"button\":\"" + com.iafenvoy.pendulum.util.ListEntries.esc(buttonLabel) + "\",\"x\":" + cx + ",\"y\":" + cy + "}";
    }

    private static RowHit findRowWithButton(java.util.List<?> children, String rowLower, String buttonLower, java.util.List<String> seen) {
        for (Object child : children) {
            if (child instanceof net.minecraft.client.gui.components.AbstractSelectionList<?> list) {
                java.util.List<?> entries = list.children();
                for (int i = 0; i < entries.size(); i++) {
                    Object entry = entries.get(i);
                    String t = entry instanceof AbstractWidget w ? w.getMessage().getString() : com.iafenvoy.pendulum.util.ListEntries.text(entry);
                    seen.add(t);
                    if (!t.toLowerCase().contains(rowLower)) continue;
                    java.util.List<AbstractWidget> candidates = new java.util.ArrayList<>();
                    java.util.List<String> buttons = new java.util.ArrayList<>();
                    if (entry instanceof AbstractWidget self) candidates.add(self);
                    if (entry instanceof net.minecraft.client.gui.components.events.ContainerEventHandler c) {
                        for (Object o : c.children()) {
                            if (o instanceof AbstractWidget aw) candidates.add(aw);
                        }
                    }
                    AbstractWidget chosen = null;
                    for (AbstractWidget aw : candidates) {
                        buttons.add(aw.getMessage().getString());
                        if (chosen == null && aw.getMessage().getString().equalsIgnoreCase(buttonLower)) chosen = aw;
                    }
                    if (chosen == null) {
                        for (AbstractWidget aw : candidates) {
                            if (aw.getMessage().getString().toLowerCase().contains(buttonLower)) {
                                chosen = aw;
                                break;
                            }
                        }
                    }
                    return new RowHit(list, entry, i, chosen, t, buttons);
                }
            }
            if (child instanceof net.minecraft.client.gui.components.events.ContainerEventHandler c && !(child instanceof net.minecraft.client.gui.components.AbstractSelectionList)) {
                RowHit r = findRowWithButton(c.children(), rowLower, buttonLower, seen);
                if (r != null) return r;
            }
        }
        return null;
    }

    /**
     * Call an arbitrary method on the current screen via reflection (HIGH RISK).
     * All exceptions are caught and returned as error JSON.
     */
    private static String callScreenMethod(String methodName) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == null) return "{\"error\":\"no screen open\"}";
            Object screen = mc.screen;
            Class<?> clazz = screen.getClass();

            // Find the method (no-arg first, then try other arities)
            java.lang.reflect.Method target = null;
            for (java.lang.reflect.Method m : clazz.getMethods()) {
                if (m.getName().equals(methodName) && m.getParameterCount() == 0) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                // Try declared methods too
                for (java.lang.reflect.Method m : clazz.getDeclaredMethods()) {
                    if (m.getName().equals(methodName) && m.getParameterCount() == 0) {
                        target = m;
                        break;
                    }
                }
            }
            if (target == null) {
                return "{\"error\":\"method not found: " + methodName + " on " + clazz.getSimpleName() + "\"}";
            }

            target.setAccessible(true);
            Object result = target.invoke(screen);
            return "{\"called\":true,\"method\":\"" + methodName + "\",\"screen\":\"" + clazz.getSimpleName() + "\",\"result\":\"" + (result != null ? result.toString().replace("\\", "\\\\").replace("\"", "\\\"") : "null") + "\"}";
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            return "{\"error\":\"invocation failed: " + (cause != null ? cause.getClass().getSimpleName() + ": " + cause.getMessage() : e.getMessage()).replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        } catch (Exception e) {
            return "{\"error\":\"" + e.getClass().getSimpleName() + ": " + e.getMessage().replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        }
    }

    /**
     * Select an item in a dropdown/list widget by text substring match.
     * Searches the widget tree for list widgets and finds matching items.
     */
    private static String selectListItem(String text) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == null) return "{\"error\":\"no screen open\"}";
            String lower = text.toLowerCase();

            // Walk all children looking for list widgets
            return selectListItemRecursive(mc.screen.children(), lower);
        } catch (Exception e) {
            return "{\"error\":\"" + e.getMessage().replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        }
    }

    private static String selectListItemRecursive(java.util.List<?> children, String target) {
        return com.iafenvoy.pendulum.util.ListEntries.selectByText(children, target);
    }

    private static String getGuiElementsJson() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == null) return "[]";
            JsonArray arr = new JsonArray();
            for (var child : mc.screen.children()) {
                JsonObject obj = new JsonObject();
                obj.addProperty("type", child.getClass().getSimpleName());
                if (child instanceof AbstractWidget w) {
                    obj.addProperty("x", w.getX());
                    obj.addProperty("y", w.getY());
                    obj.addProperty("width", w.getWidth());
                    obj.addProperty("height", w.getHeight());
                    net.minecraft.network.chat.Component msg = w.getMessage();
                    obj.addProperty("text", msg.getString());
                }
                arr.add(obj);
            }
            return GSON.toJson(arr);
        } catch (Exception e) {
            LOGGER.error("Failed to read GUI elements", e);
            return null;
        }
    }

    // ---- JSON-RPC helpers ----

    private static JsonObject makeTool(String name, String description, JsonObject inputSchema) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", name);
        tool.addProperty("description", description);
        tool.add("inputSchema", inputSchema);
        return tool;
    }

    private static JsonObject jsonSchema(String type, JsonProperty... properties) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", type);
        JsonObject props = new JsonObject();
        JsonArray required = new JsonArray();
        for (JsonProperty p : properties) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", p.type);
            prop.addProperty("description", p.description);
            props.add(p.name, prop);
            if (p.required) required.add(p.name);
        }
        schema.add("properties", props);
        if (!required.isEmpty()) schema.add("required", required);
        return schema;
    }

    private static JsonObject textContent(String text) {
        JsonObject c = new JsonObject();
        c.addProperty("type", "text");
        c.addProperty("text", text);
        return c;
    }

    private static JsonObject imageContent(String data, String mimeType) {
        JsonObject c = new JsonObject();
        c.addProperty("type", "image");
        c.addProperty("data", data);
        c.addProperty("mimeType", mimeType);
        return c;
    }

    private static JsonProperty jsonProperty(String name, String type, String description) {
        return new JsonProperty(name, type, description, true);
    }

    private static JsonProperty jsonProperty(String name, String type, String description, boolean required) {
        return new JsonProperty(name, type, description, required);
    }

    private record JsonProperty(String name, String type, String description, boolean required) {
    }

    private static String jsonRpcResult(Object id, JsonObject result) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        if (id instanceof Number) resp.addProperty("id", (Number) id);
        else if (id instanceof String) resp.addProperty("id", (String) id);
        resp.add("result", result);
        return GSON.toJson(resp);
    }

    private static String jsonRpcError(Object id, int code, String message) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        if (id instanceof Number) resp.addProperty("id", (Number) id);
        else if (id instanceof String) resp.addProperty("id", (String) id);
        else resp.add("id", null);
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        resp.add("error", err);
        return GSON.toJson(resp);
    }

    private void sendError(BufferedWriter writer, Object id, int code, String message) {
        try {
            String resp = jsonRpcError(id, code, message);
            synchronized (writer) {
                writer.write(resp);
                writer.newLine();
                writer.flush();
            }
        } catch (IOException ignored) {
        }
    }
}
