package app.tilescreen.ui;

import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import app.tilescreen.core.Json;

/**
 * Universal Remote plugin (v0.4.0):
 * - Platform presets: android_tv, apple_tv, roku, fire_tv, generic
 * - Dynamic top/bottom button rows supporting shorthand keys or custom icon|tap|hold|hold_ms entries
 * - Action prefixes: plain (remote.send_command), script.*, button.*, adb:*, app:*, mp:*
 * - Repositionable volume controls: right, left, top, bottom, or none
 * - Theme-aware swipe touchpad with continuous-repeat safety, API 18 clipPath guard, and reusable Path
 */
final class UniversalRemotePlugin extends PluginKit.Plugin {
    UniversalRemotePlugin() { super("universal_remote", "0.4.1"); }

    @Override
    String[] tiles() { return new String[]{"remote"}; }

    @Override
    String cardTitle(String card) { return ""; }

    private static final long MAX_REPEAT_MS = 15000L;
    private static final long DRAW_STALE_MS = 600L;
    private static final long DEFAULT_HOLD_MS = 500L;

    private static final class PlatformMap {
        final String up, down, left, right, center;
        final String volUp, volDown, volMute;
        final String back, power, home, menu;
        final String rewind, previous, playPause, next, fastForward;

        PlatformMap(String up, String down, String left, String right, String center,
                    String volUp, String volDown, String volMute,
                    String back, String power, String home, String menu,
                    String rewind, String previous, String playPause, String next, String fastForward) {
            this.up = up;
            this.down = down;
            this.left = left;
            this.right = right;
            this.center = center;
            this.volUp = volUp;
            this.volDown = volDown;
            this.volMute = volMute;
            this.back = back;
            this.power = power;
            this.home = home;
            this.menu = menu;
            this.rewind = rewind;
            this.previous = previous;
            this.playPause = playPause;
            this.next = next;
            this.fastForward = fastForward;
        }
    }

    private static final PlatformMap PLAT_ANDROID = new PlatformMap(
            "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "DPAD_CENTER",
            "VOLUME_UP", "VOLUME_DOWN", "VOLUME_MUTE",
            "BACK", "POWER", "HOME", "MENU",
            "MEDIA_REWIND", "MEDIA_PREVIOUS", "MEDIA_PLAY_PAUSE", "MEDIA_NEXT", "MEDIA_FAST_FORWARD");

    private static final PlatformMap PLAT_APPLE = new PlatformMap(
            "up", "down", "left", "right", "select",
            "volume_up", "volume_down", "mute",
            "menu", "wakeup", "top_menu", "top_menu",
            "skip_backward", "previous", "play_pause", "next", "skip_forward");

    private static final PlatformMap PLAT_ROKU = new PlatformMap(
            "up", "down", "left", "right", "select",
            "volume_up", "volume_down", "volume_mute",
            "back", "power", "home", "info",
            "reverse", "replay", "play", "forward", "forward");

    private static final PlatformMap PLAT_GENERIC = new PlatformMap(
            "up", "down", "left", "right", "select",
            "volume_up", "volume_down", "mute",
            "back", "power", "home", "menu",
            "rewind", "previous", "play_pause", "next", "fast_forward");

    private static final String[] DEFAULT_TOP_ROW = new String[]{"back", "power", "home", "menu"};
    private static final String[] DEFAULT_BOTTOM_ROW = new String[]{"rewind", "previous", "play_pause", "next", "fast_forward"};

    private static final class ButtonSpec {
        final String icon;
        final String tapAction;
        final String holdAction;
        final long holdMs;
        final boolean isPlayPause;

        ButtonSpec(String icon, String tapAction, String holdAction, long holdMs, boolean isPlayPause) {
            this.icon = icon;
            this.tapAction = tapAction;
            this.holdAction = holdAction;
            this.holdMs = holdMs;
            this.isPlayPause = isPlayPause;
        }
    }

    private static final class PadState {
        boolean active;
        boolean moved;
        boolean holdFired;
        float anchorX, anchorY;
        long startMs;
        long releaseMs;
        long holdDurationMs;
        long lastStepMs;
        long lastDrawMs;
        String repeatKey;
        Runnable holdTimer;
        Runnable repeatTimer;
    }

    private static final class BloomState {
        long pressMs;
        long releaseMs;
        boolean holding;
        float cx, cy;
        float maxRad;
        long durationMs;
        boolean cancelled;
        boolean fired;
        Runnable timer;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Path clipPath = new Path();
    private final Map<String, long[]> flashes = new HashMap<String, long[]>();
    private final Map<String, BloomState> blooms = new HashMap<String, BloomState>();
    private final Map<Integer, PadState> pads = new HashMap<Integer, PadState>();

    private static boolean isEmpty(String s) {
        return s == null || s.trim().length() == 0;
    }

    private static PlatformMap platformFor(String name) {
        if ("apple_tv".equals(name)) return PLAT_APPLE;
        if ("roku".equals(name)) return PLAT_ROKU;
        if ("generic".equals(name)) return PLAT_GENERIC;
        // android_tv and fire_tv share Android keycodes
        return PLAT_ANDROID;
    }

    private static List<ButtonSpec> parseRow(PluginKit.Ctx c, String optionKey, String[] fallback, PlatformMap plat) {
        Object rawVal = c.options().get(optionKey);
        List<String> tokens = new ArrayList<String>();
        if (rawVal instanceof List<?>) {
            for (Object item : (List<?>) rawVal) {
                if (item != null && !isEmpty(item.toString())) {
                    tokens.add(item.toString().trim());
                }
            }
        } else if (rawVal instanceof Object[]) {
            for (Object item : (Object[]) rawVal) {
                if (item != null && !isEmpty(item.toString())) {
                    tokens.add(item.toString().trim());
                }
            }
        } else if (rawVal instanceof String && !isEmpty((String) rawVal)) {
            String cleaned = ((String) rawVal).trim();
            if (cleaned.startsWith("[") && cleaned.endsWith("]")) {
                cleaned = cleaned.substring(1, cleaned.length() - 1);
            }
            String[] parts = cleaned.split(",");
            for (String p : parts) {
                String t = p.trim();
                if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
                    t = t.substring(1, t.length() - 1).trim();
                }
                if (!isEmpty(t)) {
                    tokens.add(t);
                }
            }
        }
        if (tokens.isEmpty()) {
            for (String f : fallback) {
                tokens.add(f);
            }
        }
        int limit = Math.min(tokens.size(), 6);
        List<ButtonSpec> out = new ArrayList<ButtonSpec>(limit);
        for (int i = 0; i < limit; i++) {
            ButtonSpec spec = parseButtonToken(tokens.get(i), plat);
            if (spec != null) {
                out.add(spec);
            }
        }
        return out;
    }

    private static ButtonSpec parseButtonToken(String token, PlatformMap plat) {
        if (isEmpty(token)) return null;
        if (token.indexOf('|') >= 0) {
            String[] parts = token.split("\\|", -1);
            String icon = parts.length > 0 ? parts[0].trim() : "";
            String tap = parts.length > 1 ? parts[1].trim() : "";
            String hold = parts.length > 2 ? parts[2].trim() : "";
            long holdMs = DEFAULT_HOLD_MS;
            if (parts.length > 3 && !isEmpty(parts[3])) {
                try {
                    holdMs = Math.max(100L, Long.parseLong(parts[3].trim()));
                } catch (NumberFormatException ignored) {
                    holdMs = DEFAULT_HOLD_MS;
                }
            }
            if (isEmpty(icon) || isEmpty(tap)) return null;
            return new ButtonSpec(icon, tap, isEmpty(hold) ? null : hold, holdMs, false);
        }

        String key = token.trim().toLowerCase();
        if ("back".equals(key))         return new ButtonSpec("keyboard-backspace", plat.back, null, 0, false);
        if ("power".equals(key))        return new ButtonSpec("power", plat.power, null, 0, false);
        if ("home".equals(key))         return new ButtonSpec("home", plat.home, null, 0, false);
        if ("menu".equals(key))         return new ButtonSpec("menu", plat.menu, null, 0, false);
        if ("rewind".equals(key))       return new ButtonSpec("rewind", plat.rewind, null, 0, false);
        if ("previous".equals(key))     return new ButtonSpec("skip-previous", plat.previous, null, 0, false);
        if ("play_pause".equals(key))   return new ButtonSpec("play-pause", plat.playPause, null, 0, true);
        if ("next".equals(key))         return new ButtonSpec("skip-next", plat.next, null, 0, false);
        if ("fast_forward".equals(key)) return new ButtonSpec("fast-forward", plat.fastForward, null, 0, false);

        // Unknown bare token: treat as raw remote command with a generic button icon
        return new ButtonSpec("radiobox-marked", token.trim(), null, 0, false);
    }

    private boolean sendAction(PluginKit.Ctx c, String action, String remoteId, String mediaPlayerId,
                               String adbEntity, String flashId) {
        if (isEmpty(action)) return false;
        String a = action.trim();
        if (a.startsWith("script.")) {
            return runScript(c, a, flashId);
        }
        if (a.startsWith("button.")) {
            return pressButton(c, a, flashId);
        }
        if (a.startsWith("adb:")) {
            return sendAdb(c, adbEntity, a.substring(4).trim(), flashId);
        }
        if (a.startsWith("app:")) {
            return launchActivity(c, remoteId, a.substring(4).trim(), flashId);
        }
        if (a.startsWith("mp:")) {
            String svc = a.substring(3).trim();
            if (!svc.startsWith("media_player.")) {
                svc = "media_player." + svc;
            }
            return sendMediaPlayer(c, svc, mediaPlayerId, null, null, flashId);
        }
        return sendRemoteKey(c, remoteId, a, flashId);
    }

    private boolean sendRemoteKey(PluginKit.Ctx c, String remoteId, String key, String flashId) {
        if (isEmpty(remoteId) || isEmpty(key)) return false;
        Map<String, String> data = new LinkedHashMap<String, String>();
        data.put("entity_id", remoteId);
        data.put("command", key);
        return dispatch(c, "remote.send_command", data, flashId);
    }

    private boolean launchActivity(PluginKit.Ctx c, String remoteId, String activity, String flashId) {
        if (isEmpty(remoteId) || isEmpty(activity)) return false;
        Map<String, String> data = new LinkedHashMap<String, String>();
        data.put("entity_id", remoteId);
        data.put("activity", activity);
        return dispatch(c, "remote.turn_on", data, flashId);
    }

    private boolean pressButton(PluginKit.Ctx c, String entityId, String flashId) {
        if (isEmpty(entityId)) return false;
        Map<String, String> data = new LinkedHashMap<String, String>();
        data.put("entity_id", entityId);
        return dispatch(c, "button.press", data, flashId);
    }

    private boolean sendMediaPlayer(PluginKit.Ctx c, String service, String mediaPlayerId,
                                    String extraKey, String extraVal, String flashId) {
        if (isEmpty(mediaPlayerId)) return false;
        Map<String, String> data = new LinkedHashMap<String, String>();
        data.put("entity_id", mediaPlayerId);
        if (extraKey != null && extraVal != null) {
            data.put(extraKey, extraVal);
        }
        return dispatch(c, service, data, flashId);
    }

    private boolean sendAdb(PluginKit.Ctx c, String adbEntity, String command, String flashId) {
        if (isEmpty(adbEntity) || isEmpty(command)) return false;
        Map<String, String> data = new LinkedHashMap<String, String>();
        data.put("entity_id", adbEntity);
        data.put("command", command);
        return dispatch(c, "androidtv.adb_command", data, flashId);
    }

    private boolean runScript(PluginKit.Ctx c, String scriptEntity, String flashId) {
        if (isEmpty(scriptEntity)) return false;
        Map<String, String> data = new LinkedHashMap<String, String>();
        data.put("entity_id", scriptEntity);
        return dispatch(c, "script.turn_on", data, flashId);
    }

    private boolean dispatch(PluginKit.Ctx c, String service, Map<String, String> data, String flashId) {
        boolean ok = c.host.perform(service, data, null);
        flashes.put(c.index + ":" + flashId, new long[]{SystemClock.uptimeMillis() + (ok ? 350 : 900), ok ? 1 : 0});
        c.host.redraw(ok ? 370 : 920);
        return ok;
    }

    private int activeGround(PluginKit.Ctx c, String flashId, boolean on) {
        long[] f = flashes.get(c.index + ":" + flashId);
        if (f != null && SystemClock.uptimeMillis() < f[0]) {
            return f[1] == 1 ? Style.BLUE : Style.RED;
        }
        return on ? Style.BLUE : 0;
    }

    private int padGround(PluginKit.Ctx c, String flashId) {
        long[] f = flashes.get(c.index + ":" + flashId);
        if (f != null && SystemClock.uptimeMillis() < f[0]) {
            int tint = f[1] == 1 ? Style.BLUE : Style.RED;
            return (0x28 << 24) | (tint & 0x00FFFFFF);
        }
        return (0x14 << 24) | (c.ink & 0x00FFFFFF);
    }

    private boolean isLit(PluginKit.Ctx c, String flashId, boolean on) {
        long[] f = flashes.get(c.index + ":" + flashId);
        return on || (f != null && SystemClock.uptimeMillis() < f[0]);
    }

    private void drawBloom(PluginKit.Ctx c, RectF r, float rad, float cx, float cy, float currentRad, float alpha) {
        int mutedBlue = (Math.round(0x38 * alpha) << 24) | (Style.BLUE & 0x00FFFFFF);
        c.fill.setColor(mutedBlue);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
            clipPath.rewind();
            clipPath.addRoundRect(r, rad, rad, Path.Direction.CW);
            c.c.save();
            c.c.clipPath(clipPath);
            c.c.drawCircle(cx, cy, currentRad, c.fill);
            c.c.restore();
        } else {
            c.c.drawRoundRect(r, rad, rad, c.fill);
        }
    }

    private void drawButton(final PluginKit.Ctx c, final RectF r, String icon, final String flashId,
                            boolean on, float iconScale, final Runnable onTap, final Runnable onHold, final long holdMs) {
        final String stateKey = c.index + ":" + flashId;
        float rad = Math.min(r.width(), r.height()) * 0.28f;

        int ground = activeGround(c, flashId, on);
        if (ground != 0) {
            c.fill.setColor(ground);
            c.c.drawRoundRect(r, rad, rad, c.fill);
        }

        BloomState b = blooms.get(stateKey);
        if (b != null) {
            long now = SystemClock.uptimeMillis();
            long elapsed = now - b.pressMs;
            float t = Math.min(1.0f, elapsed / (float) b.durationMs);
            float ease = t * (2.0f - t);
            float currentRad = b.maxRad * ease;

            float alpha = 1.0f;
            if (!b.holding) {
                long relElapsed = now - b.releaseMs;
                float relDur = 180.0f;
                if (relElapsed >= relDur) {
                    blooms.remove(stateKey);
                    b = null;
                } else {
                    alpha = 1.0f - (relElapsed / relDur);
                }
            }

            if (b != null) {
                drawBloom(c, r, rad, b.cx, b.cy, currentRad, alpha);
                if (!b.fired || !b.holding) {
                    c.host.redraw(20);
                }
            }
        }

        int ink = isLit(c, flashId, on) ? 0xFFFFFFFF : c.ink;
        float iconSize = Math.min(r.height(), r.width()) * iconScale;
        c.icon(icon, r.centerX(), r.centerY() + iconSize * 0.36f, iconSize, ink);

        final RectF bounds = new RectF(r);
        c.host.drag(bounds, new PluginKit.Drag() {
            public void at(float x, float y, boolean done) {
                BloomState st = blooms.get(stateKey);
                if (!done) {
                    if (st == null || !st.holding) {
                        if (st != null && st.timer != null) {
                            handler.removeCallbacks(st.timer);
                        }
                        final BloomState next = new BloomState();
                        next.pressMs = SystemClock.uptimeMillis();
                        next.holding = true;
                        next.cx = x;
                        next.cy = y;
                        next.maxRad = (float) Math.hypot(bounds.width(), bounds.height()) * 0.65f;
                        next.durationMs = onHold != null ? holdMs : 300L;
                        if (onHold != null) {
                            next.timer = new Runnable() {
                                public void run() {
                                    if (next.holding && !next.cancelled && !next.fired) {
                                        next.fired = true;
                                        onHold.run();
                                    }
                                }
                            };
                            handler.postDelayed(next.timer, holdMs);
                        }
                        blooms.put(stateKey, next);
                        c.host.redraw(20);
                    } else if (onHold != null && !st.fired && !st.cancelled && !bounds.contains(x, y)) {
                        st.cancelled = true;
                        if (st.timer != null) {
                            handler.removeCallbacks(st.timer);
                        }
                        c.host.redraw(0);
                    }
                } else {
                    if (st != null && st.holding) {
                        st.holding = false;
                        st.releaseMs = SystemClock.uptimeMillis();
                        if (st.timer != null) {
                            handler.removeCallbacks(st.timer);
                        }
                        if (onHold != null) {
                            if (!st.fired && !st.cancelled && bounds.contains(x, y)) {
                                onTap.run();
                            }
                        } else if (bounds.contains(x, y)) {
                            onTap.run();
                        }
                        c.host.redraw(20);
                    }
                }
            }
        });
    }

    @Override
    boolean drawTile(String tile, final PluginKit.Ctx c) {
        if ("remote".equals(tile)) {
            return drawRemoteTile(c);
        }
        return false;
    }

    @Override
    boolean drawCard(String card, final PluginKit.Ctx c) {
        return false;
    }

    private boolean drawRemoteTile(final PluginKit.Ctx c) {
        final PlatformMap plat = platformFor(c.option("platform", "android_tv"));
        final String defaultRemote = c.entity != null && c.entity.startsWith("remote.") ? c.entity : "";
        final String defaultMp = c.entity != null && c.entity.startsWith("media_player.") ? c.entity : "";

        final String remoteId = c.option("remote_id", defaultRemote);
        final String mediaPlayerId = c.option("media_player_id", defaultMp);
        final String adbEntity = c.option("adb_entity", "");
        final String volPos = c.option("volume_position", "right");
        final boolean volViaMediaPlayer = c.flag("volume_via_media_player", true);

        String state = c.data().get("state") instanceof String ? (String) c.data().get("state") : "";
        Map<String, Object> attrs = Json.obj(c.data().get("attributes"));
        final boolean isMuted = attrs != null && Boolean.TRUE.equals(attrs.get("is_volume_muted"));
        final boolean isPlaying = "playing".equals(state);

        List<ButtonSpec> topRow = parseRow(c, "top_row", DEFAULT_TOP_ROW, plat);
        List<ButtonSpec> bottomRow = parseRow(c, "bottom_row", DEFAULT_BOTTOM_ROW, plat);

        RectF b = c.box;
        float gap = Math.max(c.u * 0.6f, 1.0f * c.mm);
        float rowH = Math.min(b.height() * 0.16f, 12.5f * c.mm);

        // ---- Row 1: Dynamic top row ----
        drawButtonRow(c, topRow, b.left, b.top, b.width(), rowH, gap, "top_", isPlaying,
                remoteId, mediaPlayerId, adbEntity);

        // ---- Row 2: Touchpad + repositionable Volume controls ----
        float centerTop = b.top + rowH + gap * 1.4f;
        float centerBottom = b.bottom - rowH - gap * 1.4f;
        float centerH = Math.max(10 * c.mm, centerBottom - centerTop);
        RectF centerBox = new RectF(b.left, centerTop, b.right, centerTop + centerH);

        drawCenterArea(c, centerBox, gap, volPos, plat, remoteId, mediaPlayerId, adbEntity,
                volViaMediaPlayer, isMuted);

        // ---- Row 3: Dynamic bottom row ----
        float row3Top = b.bottom - rowH;
        drawButtonRow(c, bottomRow, b.left, row3Top, b.width(), rowH, gap, "bot_", isPlaying,
                remoteId, mediaPlayerId, adbEntity);

        return true;
    }

    private void drawButtonRow(final PluginKit.Ctx c, List<ButtonSpec> row, float left, float top,
                               float width, float height, float gap, String prefix, boolean isPlaying,
                               final String remoteId, final String mediaPlayerId, final String adbEntity) {
        int count = row.size();
        if (count == 0) return;
        float colW = (width - (count - 1) * gap) / count;
        float iconScale = 0.76f;

        for (int i = 0; i < count; i++) {
            final ButtonSpec spec = row.get(i);
            final String fid = prefix + i;
            Runnable onTap = new Runnable() {
                public void run() {
                    sendAction(c, spec.tapAction, remoteId, mediaPlayerId, adbEntity, fid);
                }
            };
            Runnable onHold = null;
            if (!isEmpty(spec.holdAction)) {
                onHold = new Runnable() {
                    public void run() {
                        sendAction(c, spec.holdAction, remoteId, mediaPlayerId, adbEntity, fid);
                    }
                };
            }
            boolean lit = spec.isPlayPause && isPlaying;
            drawButton(c, cell(left, top, colW, height, i, gap), spec.icon, fid, lit, iconScale,
                    onTap, onHold, spec.holdMs);
        }
    }

    private void drawCenterArea(final PluginKit.Ctx c, RectF box, float gap, String volPos,
                                final PlatformMap plat, final String remoteId, final String mediaPlayerId,
                                final String adbEntity, final boolean volViaMediaPlayer, final boolean isMuted) {
        if ("none".equals(volPos)) {
            drawTouchpad(c, box, plat, remoteId, mediaPlayerId, adbEntity);
            return;
        }

        if ("top".equals(volPos) || "bottom".equals(volPos)) {
            float volH = Math.min(box.height() * 0.24f, 12.0f * c.mm);
            RectF volRect, padRect;
            if ("top".equals(volPos)) {
                volRect = new RectF(box.left, box.top, box.right, box.top + volH);
                padRect = new RectF(box.left, volRect.bottom + gap * 1.4f, box.right, box.bottom);
            } else {
                volRect = new RectF(box.left, box.bottom - volH, box.right, box.bottom);
                padRect = new RectF(box.left, box.top, box.right, volRect.top - gap * 1.4f);
            }
            drawTouchpad(c, padRect, plat, remoteId, mediaPlayerId, adbEntity);
            drawVolumeBarHorizontal(c, volRect, gap, plat, remoteId, mediaPlayerId, volViaMediaPlayer, isMuted);
            return;
        }

        // Left or Right vertical rocker
        float volW = Math.min(box.width() * 0.19f, 14 * c.mm);
        RectF volRect, padRect;
        if ("left".equals(volPos)) {
            volRect = new RectF(box.left, box.top, box.left + volW, box.bottom);
            padRect = new RectF(volRect.right + gap * 1.4f, box.top, box.right, box.bottom);
        } else {
            volRect = new RectF(box.right - volW, box.top, box.right, box.bottom);
            padRect = new RectF(box.left, box.top, volRect.left - gap * 1.4f, box.bottom);
        }
        drawTouchpad(c, padRect, plat, remoteId, mediaPlayerId, adbEntity);
        drawVolumeBarVertical(c, volRect, gap, plat, remoteId, mediaPlayerId, volViaMediaPlayer, isMuted);
    }

    private void drawVolumeBarVertical(final PluginKit.Ctx c, RectF r, float gap, final PlatformMap plat,
                                       final String remoteId, final String mediaPlayerId,
                                       final boolean volViaMediaPlayer, final boolean isMuted) {
        float btnH = (r.height() - 2 * gap) / 3f;
        float iconScale = 0.68f;

        drawButton(c, new RectF(r.left, r.top, r.right, r.top + btnH), "volume-plus", "vol_up", false, iconScale,
                new Runnable() {
                    public void run() {
                        if (volViaMediaPlayer && !isEmpty(mediaPlayerId)) {
                            sendMediaPlayer(c, "media_player.volume_up", mediaPlayerId, null, null, "vol_up");
                        } else {
                            sendRemoteKey(c, remoteId, plat.volUp, "vol_up");
                        }
                    }
                }, null, 0);

        drawButton(c, new RectF(r.left, r.top + btnH + gap, r.right, r.top + 2 * btnH + gap),
                "volume-off", "vol_mute", isMuted, iconScale,
                new Runnable() {
                    public void run() {
                        if (volViaMediaPlayer && !isEmpty(mediaPlayerId)) {
                            sendMediaPlayer(c, "media_player.volume_mute", mediaPlayerId,
                                    "is_volume_muted", String.valueOf(!isMuted), "vol_mute");
                        } else {
                            sendRemoteKey(c, remoteId, plat.volMute, "vol_mute");
                        }
                    }
                }, null, 0);

        drawButton(c, new RectF(r.left, r.top + 2 * (btnH + gap), r.right, r.bottom),
                "volume-minus", "vol_down", false, iconScale,
                new Runnable() {
                    public void run() {
                        if (volViaMediaPlayer && !isEmpty(mediaPlayerId)) {
                            sendMediaPlayer(c, "media_player.volume_down", mediaPlayerId, null, null, "vol_down");
                        } else {
                            sendRemoteKey(c, remoteId, plat.volDown, "vol_down");
                        }
                    }
                }, null, 0);
    }

    private void drawVolumeBarHorizontal(final PluginKit.Ctx c, RectF r, float gap, final PlatformMap plat,
                                         final String remoteId, final String mediaPlayerId,
                                         final boolean volViaMediaPlayer, final boolean isMuted) {
        float btnW = (r.width() - 2 * gap) / 3f;
        float iconScale = 0.68f;

        drawButton(c, cell(r.left, r.top, btnW, r.height(), 0, gap), "volume-minus", "vol_down", false, iconScale,
                new Runnable() {
                    public void run() {
                        if (volViaMediaPlayer && !isEmpty(mediaPlayerId)) {
                            sendMediaPlayer(c, "media_player.volume_down", mediaPlayerId, null, null, "vol_down");
                        } else {
                            sendRemoteKey(c, remoteId, plat.volDown, "vol_down");
                        }
                    }
                }, null, 0);

        drawButton(c, cell(r.left, r.top, btnW, r.height(), 1, gap), "volume-off", "vol_mute", isMuted, iconScale,
                new Runnable() {
                    public void run() {
                        if (volViaMediaPlayer && !isEmpty(mediaPlayerId)) {
                            sendMediaPlayer(c, "media_player.volume_mute", mediaPlayerId,
                                    "is_volume_muted", String.valueOf(!isMuted), "vol_mute");
                        } else {
                            sendRemoteKey(c, remoteId, plat.volMute, "vol_mute");
                        }
                    }
                }, null, 0);

        drawButton(c, cell(r.left, r.top, btnW, r.height(), 2, gap), "volume-plus", "vol_up", false, iconScale,
                new Runnable() {
                    public void run() {
                        if (volViaMediaPlayer && !isEmpty(mediaPlayerId)) {
                            sendMediaPlayer(c, "media_player.volume_up", mediaPlayerId, null, null, "vol_up");
                        } else {
                            sendRemoteKey(c, remoteId, plat.volUp, "vol_up");
                        }
                    }
                }, null, 0);
    }

    private void drawTouchpad(final PluginKit.Ctx c, final RectF r, final PlatformMap plat,
                              final String remoteId, final String mediaPlayerId, final String adbEntity) {
        c.fill.setColor(padGround(c, "pad"));
        float rad = Math.min(r.width(), r.height()) * 0.12f;
        c.c.drawRoundRect(r, rad, rad, c.fill);

        PadState activePad = pads.get(c.index);
        if (activePad != null) {
            activePad.lastDrawMs = SystemClock.uptimeMillis();
        }
        if (activePad != null && !activePad.moved && activePad.holdDurationMs > 0
                && (activePad.active || activePad.releaseMs > 0)) {
            long now = SystemClock.uptimeMillis();
            long elapsed = (activePad.active ? now : activePad.releaseMs) - activePad.startMs;
            float t = Math.min(1.0f, Math.max(0f, elapsed) / (float) activePad.holdDurationMs);
            float ease = t * (2.0f - t);
            float currentRad = ((float) Math.hypot(r.width(), r.height()) * 0.55f) * ease;

            float alpha = 1.0f;
            boolean fading = false;
            if (!activePad.active) {
                long relElapsed = now - activePad.releaseMs;
                float relDur = 180.0f;
                if (relElapsed >= relDur) {
                    activePad.releaseMs = 0;
                    alpha = 0f;
                } else {
                    alpha = 1.0f - (relElapsed / relDur);
                    fading = true;
                }
            }

            if (alpha > 0f) {
                drawBloom(c, r, rad, r.centerX(), r.centerY(), currentRad, alpha);
                if ((activePad.active && !activePad.holdFired) || fading) {
                    c.host.redraw(20);
                }
            }
        }

        final float stepDist = (float) Math.max(3.0, c.number("touchpad_step_mm", 7.0)) * c.mm;
        final float tapSlop = Math.min(stepDist * 0.6f, 5.0f * c.mm);
        final long minIntervalMs = (long) Math.max(50.0, c.number("touchpad_repeat_ms", 140.0));
        final long padHoldMs = (long) Math.max(200.0, c.number("touchpad_hold_ms", 500.0));
        final String padHoldAction = c.option("pad_hold_action", "");

        final RectF bounds = new RectF(r);
        c.host.drag(bounds, new PluginKit.Drag() {
            public void at(float x, float y, boolean done) {
                PadState st = pads.get(c.index);
                if (st == null) {
                    st = new PadState();
                    pads.put(c.index, st);
                }
                if (!done) {
                    if (!st.active) {
                        st.active = true;
                        st.moved = false;
                        st.holdFired = false;
                        st.releaseMs = 0;
                        st.repeatKey = null;
                        st.anchorX = x;
                        st.anchorY = y;
                        st.startMs = SystemClock.uptimeMillis();
                        st.lastDrawMs = st.startMs;
                        st.holdDurationMs = isEmpty(padHoldAction) ? 300L : padHoldMs;
                        st.lastStepMs = 0;
                        final PadState current = st;
                        if (current.holdTimer != null) {
                            handler.removeCallbacks(current.holdTimer);
                        }
                        if (current.repeatTimer != null) {
                            handler.removeCallbacks(current.repeatTimer);
                        }
                        if (!isEmpty(padHoldAction)) {
                            current.holdTimer = new Runnable() {
                                public void run() {
                                    if (current.active && !current.moved && !current.holdFired) {
                                        current.holdFired = true;
                                        sendAction(c, padHoldAction, remoteId, mediaPlayerId, adbEntity, "pad");
                                    }
                                }
                            };
                            handler.postDelayed(current.holdTimer, padHoldMs);
                        }
                        c.host.redraw(20);
                        return;
                    }
                    if (st.holdFired) return;

                    float dx = x - st.anchorX;
                    float dy = y - st.anchorY;
                    float dist = (float) Math.hypot(dx, dy);

                    if (!st.moved && dist >= tapSlop) {
                        st.moved = true;
                        if (st.holdTimer != null) {
                            handler.removeCallbacks(st.holdTimer);
                        }
                        c.host.redraw(0);
                    }

                    long now = SystemClock.uptimeMillis();
                    if (dist >= stepDist) {
                        String key;
                        if (Math.abs(dx) > Math.abs(dy)) {
                            key = dx > 0 ? plat.right : plat.left;
                        } else {
                            key = dy > 0 ? plat.down : plat.up;
                        }

                        boolean directionChanged = !key.equals(st.repeatKey);
                        st.anchorX = x;
                        st.anchorY = y;
                        st.moved = true;
                        st.repeatKey = key;

                        if (directionChanged || (now - st.lastStepMs) >= minIntervalMs) {
                            sendRemoteKey(c, remoteId, key, "pad");
                            st.lastStepMs = now;
                        }

                        final PadState current = st;
                        if (current.repeatTimer != null) {
                            handler.removeCallbacks(current.repeatTimer);
                        }
                        current.repeatTimer = new Runnable() {
                            public void run() {
                                long t = SystemClock.uptimeMillis();
                                if (!current.active || current.repeatKey == null || current.holdFired
                                        || (t - current.lastDrawMs) > DRAW_STALE_MS
                                        || (t - current.startMs) > MAX_REPEAT_MS) {
                                    current.active = false;
                                    current.repeatKey = null;
                                    return;
                                }
                                sendRemoteKey(c, remoteId, current.repeatKey, "pad");
                                current.lastStepMs = t;
                                handler.postDelayed(this, minIntervalMs);
                            }
                        };
                        handler.postDelayed(current.repeatTimer, minIntervalMs);
                    }
                } else {
                    if (!st.active) return;
                    if (st.holdTimer != null) {
                        handler.removeCallbacks(st.holdTimer);
                    }
                    if (st.repeatTimer != null) {
                        handler.removeCallbacks(st.repeatTimer);
                    }
                    st.active = false;
                    st.repeatKey = null;
                    st.releaseMs = SystemClock.uptimeMillis();
                    if (!st.moved && !st.holdFired) {
                        sendRemoteKey(c, remoteId, plat.center, "pad");
                    }
                    c.host.redraw(20);
                }
            }
        });
    }

    private static RectF cell(float left, float top, float w, float h, int col, float gap) {
        float x = left + col * (w + gap);
        return new RectF(x, top, x + w, top + h);
    }
}