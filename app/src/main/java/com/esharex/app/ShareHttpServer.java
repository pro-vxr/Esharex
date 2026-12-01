package com.esharex.app;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.common.BitMatrix;
import java.io.*;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.*;
import java.text.Normalizer;
import java.security.MessageDigest;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

public class ShareHttpServer extends NanoHTTPD {
    private final Context context;
    private final File uploadsDir, dataDir, thumbsDir;
    private final List<JSONObject> messages = new CopyOnWriteArrayList<>();
    private final List<JSONObject> directMessages = new CopyOnWriteArrayList<>();
    private final Map<String, JSONObject> users = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicLong eventSequence = new AtomicLong(0L);
    private final AtomicLong syncCounter = new AtomicLong(0L);
    private final Object changeLock = new Object();
    private long changeToken = 0L;
    private volatile Runnable changeListener;
    private volatile Runnable pokeListener;
    private volatile boolean merging = false;
    void setListeners(Runnable onLocalChange, Runnable onPoke) { changeListener = onLocalChange; pokeListener = onPoke; }
    private final File messagesFile, dmFile, usersFile;

    public ShareHttpServer(Context context, File dataDir) {
        super("0.0.0.0", 8080);
        this.context = context.getApplicationContext();
        this.dataDir = dataDir;
        this.uploadsDir = new File(dataDir, "uploads");
        if (!uploadsDir.exists()) uploadsDir.mkdirs();
        this.thumbsDir = new File(dataDir, "thumbs");
        if (!thumbsDir.exists()) thumbsDir.mkdirs();
        messagesFile = new File(dataDir, "messages.json");
        dmFile = new File(dataDir, "direct-messages.json");
        usersFile = new File(dataDir, "users.json");
        loadArray(messagesFile, messages);
        loadArray(dmFile, directMessages);
        initSyncSeq();
        loadUsers();
        long maxSequence = 0L;
        for (JSONObject message : messages) maxSequence = Math.max(maxSequence, message.optLong("eventSeq", 0L));
        for (JSONObject message : directMessages) maxSequence = Math.max(maxSequence, message.optLong("eventSeq", 0L));
        eventSequence.set(maxSequence);
    }

    @Override public Response serve(IHTTPSession session) {
        try {
            String uri = session.getUri();
            Method method = session.getMethod();
            if (Method.OPTIONS.equals(method)) { Response r = newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, ""); addCors(r); return r; }
            if ("/api/health".equals(uri)) return json(new JSONObject().put("ok", true).put("app", "eShareX").put("version", "2.8.4"));
            if ("/api/pair/info".equals(uri) && Method.GET.equals(method)) return pairInfo(session);
            if ("/api/events/wait".equals(uri) && Method.GET.equals(method)) return waitForChange(session);
            if ("/api/sync/poke".equals(uri) && Method.GET.equals(method)) { Runnable p = pokeListener; if (p != null) p.run(); return json(new JSONObject().put("ok", true)); }
            if ("/api/sync/export".equals(uri) && Method.GET.equals(method)) return syncExport(session);
            if ("/api/pair/code".equals(uri) && Method.GET.equals(method)) return json(new JSONObject().put("code", PairingCode.get(context)));
            if ("/api/server-info".equals(uri)) {
                String ip = getLocalIp();
                String deviceId = context.getSharedPreferences("esharex_identity", Context.MODE_PRIVATE).getString("device_id", "");
                return json(new JSONObject().put("ip", ip).put("port", 8080).put("available", !"127.0.0.1".equals(ip)).put("address", "http://" + ip + ":8080").put("deviceId", deviceId).put("hostSince", PairingCode.since(context)).put("messages", messages.size() + directMessages.size()));
            }
            if ("/api/qr".equals(uri) && Method.GET.equals(method)) return qrCode(session);
            if ("/api/register".equals(uri) && Method.POST.equals(method)) return register(session);
            if ("/api/leave".equals(uri) && Method.POST.equals(method)) return leave(session);
            if ("/api/users".equals(uri) && Method.GET.equals(method)) return listUsers(session);
            if ("/api/presence".equals(uri) && Method.POST.equals(method)) return heartbeat(session);
            if ("/api/unread".equals(uri) && Method.GET.equals(method)) return unreadSummary(session);
            if ("/api/read".equals(uri) && Method.POST.equals(method)) return markRead(session);
            if ("/api/notifications".equals(uri) && Method.GET.equals(method)) return notificationEvents(session);
            if ("/api/messages".equals(uri) && Method.GET.equals(method)) return json(previewArray(messages));
            if ("/api/message/full".equals(uri) && Method.GET.equals(method)) return messageFull(session);
            if ("/api/chat".equals(uri) && Method.POST.equals(method)) return handleChat(session);
            if ("/api/chat/edit".equals(uri) && Method.POST.equals(method)) return editChatMessage(session);
            if ("/api/dm".equals(uri) && Method.GET.equals(method)) return listDirectMessages(session);
            if ("/api/dm/edit".equals(uri) && Method.POST.equals(method)) return editDirectMessage(session);
            if ("/api/dm".equals(uri) && Method.POST.equals(method)) return sendDirectMessage(session);
            if ("/api/export/chat".equals(uri) && Method.GET.equals(method)) return exportChat();
            if ("/api/export/dm".equals(uri) && Method.GET.equals(method)) return exportDirectMessages(session);
            if ("/api/upload".equals(uri) && Method.POST.equals(method)) return handleUpload(session);
            if (uri.startsWith("/uploads/thumb/") && Method.GET.equals(method)) return serveThumb(uri.substring("/uploads/thumb/".length()));
            if (uri.startsWith("/uploads/")) return serveUpload(uri.substring("/uploads/".length()), session);
            if ("/".equals(uri) || "/chat".equals(uri) || "/friends".equals(uri)) return asset("index.html", "text/html; charset=utf-8");
            if (uri.matches("/[A-Za-z0-9._/-]+") && !uri.contains("..")) return asset(uri.substring(1), mimeFor(uri));
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found");
        } catch (Exception e) { return jsonError(Response.Status.INTERNAL_ERROR, e.getMessage()); }
    }


    private final java.util.Map<String, long[]> pairFailures = new java.util.HashMap<>();
    private Response pairInfo(IHTTPSession session) throws Exception {
        String supplied = session.getParms().getOrDefault("code", "");
        String remote = String.valueOf(session.getRemoteIpAddress());
        long now = System.currentTimeMillis();
        synchronized (pairFailures) {
            long[] f = pairFailures.get(remote);
            if (f != null && now - f[1] > 60000L) { pairFailures.remove(remote); f = null; }
            if (f != null && f[0] >= 12) return jsonError(Response.Status.FORBIDDEN, "Too many wrong codes. Wait a minute.");
        }
        boolean valid = PairingCode.get(context).equals(supplied);
        if (!valid) {
            synchronized (pairFailures) {
                long[] f = pairFailures.get(remote);
                if (f == null) pairFailures.put(remote, new long[]{1, now}); else f[0]++;
            }
            return jsonError(Response.Status.FORBIDDEN, "Pairing code is invalid");
        }
        String deviceId = context.getSharedPreferences("esharex_identity", Context.MODE_PRIVATE).getString("device_id", "");
        return json(new JSONObject().put("ok", true).put("deviceId", deviceId).put("name", "eShareX host"));
    }

    private JSONObject readBody(IHTTPSession session) throws Exception {
        Map<String,String> files = new HashMap<>(); session.parseBody(files);
        String raw = files.get("postData"); return new JSONObject(raw == null ? "{}" : raw);
    }

    private Response qrCode(IHTTPSession session) throws Exception {
        String value = session.getParms().get("text");
        if (value == null || value.trim().isEmpty()) value = "http://" + getLocalIp() + ":8080";
        BitMatrix matrix = new MultiFormatWriter().encode(value, BarcodeFormat.QR_CODE, 320, 320);
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(320, 320, android.graphics.Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 320; y++) for (int x = 0; x < 320; x++)
            bitmap.setPixel(x, y, matrix.get(x, y) ? android.graphics.Color.BLACK : android.graphics.Color.WHITE);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output);
        bitmap.recycle();
        Response response = newFixedLengthResponse(Response.Status.OK, "image/png", new ByteArrayInputStream(output.toByteArray()), output.size());
        addCors(response);
        return response;
    }

    private Response register(IHTTPSession session) throws Exception {
        JSONObject in = readBody(session);
        String id = safeText(in.optString("id", ""), 80);
        String name = safeText(in.optString("name", "Guest"), 32);
        String legacyId = safeText(in.optString("legacyId", ""), 80);
        if (id.isEmpty() || name.isEmpty())
            return jsonError(Response.Status.BAD_REQUEST, "Device ID and name are required");

        // Identity belongs to the phone (or browser), not to the username: two people may use the same
        // name and still have separate chats, and the same phone keeps its chat when the name changes.
        synchronized (users) {
            long now = System.currentTimeMillis();
            JSONObject user = users.get(id);
            boolean upgraded = false;
            if (user == null && !legacyId.isEmpty() && !legacyId.equals(id)) {
                JSONObject legacy = users.get(legacyId);                 // old username-based identity of this phone
                if (legacy != null) { user = new JSONObject(legacy.toString()); upgraded = true; }
            }
            if (user == null) user = new JSONObject().put("joinedAt", now);
            String previousName = user.optString("name", "");
            long previousSeen = user.optLong("lastSeen", 0L);
            user.put("id", id).put("name", name).put("lastSeen", now);
            if (previousSeen == 0L || now - previousSeen > 45000L || !user.has("notificationCursorSeq"))
                user.put("notificationCursorSeq", currentEventSequence());
            users.put(id, user);
            if (upgraded) { migrateUserReferences(legacyId, id); users.remove(legacyId); }
            boolean renamed = !previousName.isEmpty() && !previousName.equals(name);
            if (renamed) renameUserInMessages(id, name);
            saveUsers();
            if (upgraded) { saveArray(messagesFile, messages); saveArray(dmFile, directMessages); }
            return json(new JSONObject().put("success", true).put("canonicalId", id).put("user", user).put("mergedRecords", upgraded ? 1 : 0));
        }
    }

    private void renameUserInMessages(String id, String name) throws Exception {
        for (JSONObject msg : messages) if (id.equals(msg.optString("userId")) && msg.has("username")) msg.put("username", name);
        for (JSONObject msg : directMessages) if (id.equals(msg.optString("from")) && msg.has("username")) msg.put("username", name);
        saveArray(messagesFile, messages);
        saveArray(dmFile, directMessages);
    }

    private String normalizeUsername(String name) {
        if (name == null) return "";
        return Normalizer.normalize(name.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private String stableUsernameId(String normalizedName) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalizedName.getBytes("UTF-8"));
        StringBuilder hex = new StringBuilder("user-");
        for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return hex.toString();
    }

    private void mergeReadState(JSONObject target, JSONObject source) throws Exception {
        target.put("generalReadAt", Math.max(target.optLong("generalReadAt", 0), source.optLong("generalReadAt", 0)));
        target.put("notificationCursorSeq", Math.max(target.optLong("notificationCursorSeq", 0), source.optLong("notificationCursorSeq", 0)));
        JSONObject targetDM = target.optJSONObject("dmReadAt");
        if (targetDM == null) targetDM = new JSONObject();
        JSONObject sourceDM = source.optJSONObject("dmReadAt");
        if (sourceDM != null) {
            java.util.Iterator<String> keys = sourceDM.keys();
            while (keys.hasNext()) {
                String peer = keys.next();
                targetDM.put(peer, Math.max(targetDM.optLong(peer, 0), sourceDM.optLong(peer, 0)));
            }
        }
        target.put("dmReadAt", targetDM);
    }

    private void migrateUserReferences(String oldId, String newId) throws Exception {
        for (JSONObject msg : messages) if (oldId.equals(msg.optString("userId"))) msg.put("userId", newId);
        for (JSONObject msg : directMessages) {
            if (oldId.equals(msg.optString("from"))) msg.put("from", newId);
            if (oldId.equals(msg.optString("to"))) msg.put("to", newId);
        }
        for (JSONObject user : users.values()) {
            JSONObject dmReadAt = user.optJSONObject("dmReadAt");
            if (dmReadAt != null && dmReadAt.has(oldId)) {
                dmReadAt.put(newId, Math.max(dmReadAt.optLong(newId, 0), dmReadAt.optLong(oldId, 0)));
                dmReadAt.remove(oldId);
            }
        }
    }
    private Response leave(IHTTPSession session) throws Exception {
        JSONObject in = readBody(session);
        String id = safeText(in.optString("id", ""), 80);
        if (id.isEmpty()) return jsonError(Response.Status.BAD_REQUEST, "Device ID is required");
        JSONObject user = users.get(id);
        if (user != null) {
            user.put("lastSeen", 0);
            user.put("notificationCursor", System.currentTimeMillis());
            saveUsers();
        }
        return json(new JSONObject().put("success", true).put("left", true));
    }

    private Response heartbeat(IHTTPSession session) throws Exception {
        JSONObject in = readBody(session); String id = safeText(in.optString("id", ""), 80);
        JSONObject user = users.get(id);
        if (user == null) return jsonError(Response.Status.UNAUTHORIZED, "Register first");
        long nowSeen = System.currentTimeMillis();
        user.put("lastSeen", nowSeen); usersDirty = true;
        if (nowSeen - lastUsersSave > 60000L) saveUsers();
        return json(new JSONObject().put("success", true).put("online", true));
    }
    private Response listUsers(IHTTPSession session) throws Exception {
        String self = session.getParms().get("id"); JSONArray arr = new JSONArray(); long now = System.currentTimeMillis();
        for (JSONObject u : users.values()) {
            long seen = u.optLong("lastSeen", 0);
            JSONObject item = new JSONObject().put("id", u.optString("id"))
                .put("name", u.optString("name", "Member"))
                .put("joinedAt", u.optLong("joinedAt", 0))
                .put("lastSeen", seen)
                .put("online", seen > 0 && now - seen < 45000)
                .put("self", u.optString("id").equals(self));
            arr.put(item);
        }
        return json(arr);
    }
    private Response unreadSummary(IHTTPSession session) throws Exception {
        String me = safeText(session.getParms().get("id"), 80);
        JSONObject user = users.get(me);
        if (user == null) return jsonError(Response.Status.UNAUTHORIZED, "Register before checking unread messages");
        long generalReadAt = user.optLong("generalReadAt", 0);
        int generalUnread = 0;
        for (JSONObject msg : messages) {
            if (!me.equals(msg.optString("userId")) && msg.optLong("timestamp", 0) > generalReadAt) generalUnread++;
        }
        JSONObject dmReadAt = user.optJSONObject("dmReadAt");
        if (dmReadAt == null) dmReadAt = new JSONObject();
        JSONObject direct = new JSONObject();
        int totalDM = 0;
        for (JSONObject msg : directMessages) {
            if (!me.equals(msg.optString("to"))) continue;
            String peer = msg.optString("from");
            long readAt = dmReadAt.optLong(peer, 0);
            if (msg.optLong("timestamp", 0) > readAt) {
                direct.put(peer, direct.optInt(peer, 0) + 1);
                totalDM++;
            }
        }
        return json(new JSONObject().put("general", generalUnread).put("direct", direct)
            .put("total", generalUnread + totalDM));
    }

    private Response markRead(IHTTPSession session) throws Exception {
        JSONObject in = readBody(session);
        String me = safeText(in.optString("id", ""), 80);
        String peer = safeText(in.optString("peer", ""), 80);
        JSONObject user = users.get(me);
        if (user == null) return jsonError(Response.Status.UNAUTHORIZED, "Register before marking messages read");
        // The client acknowledges only the newest message it actually loaded.
        // Using wall-clock time here could mark a message read before it was rendered.
        long through = in.optLong("through", 0L);
        if (peer.isEmpty()) {
            long previous = user.optLong("generalReadAt", 0L);
            user.put("generalReadAt", Math.max(previous, through));
        } else {
            JSONObject readAt = user.optJSONObject("dmReadAt");
            if (readAt == null) readAt = new JSONObject();
            readAt.put(peer, Math.max(readAt.optLong(peer, 0L), through));
            user.put("dmReadAt", readAt);
        }
        saveUsers();
        return json(new JSONObject().put("success", true).put("readAt", through));
    }

    private Response notificationEvents(IHTTPSession session) throws Exception {
        String me = safeText(session.getParms().get("id"), 80);
        JSONObject user = users.get(me);
        if (user == null) return jsonError(Response.Status.UNAUTHORIZED, "Register before checking notifications");
        long cursor = user.optLong("notificationCursorSeq", 0L);
        // Take a stable upper bound before scanning. Messages arriving after this point
        // receive a larger sequence and will be returned by the next poll.
        long upperBound = currentEventSequence();
        JSONArray events = new JSONArray();
        for (JSONObject msg : messages) {
            long seq = msg.optLong("eventSeq", 0L);
            if (seq > cursor && seq <= upperBound && !me.equals(msg.optString("userId"))) {
                events.put(new JSONObject().put("kind", "general").put("id", msg.optString("id"))
                    .put("sender", msg.optString("username", "General chat"))
                    .put("text", shortText(msg.optString("text", msg.optString("caption", "New attachment")), 300))
                    .put("timestamp", msg.optLong("timestamp", 0L)).put("eventSeq", seq));
            }
        }
        for (JSONObject msg : directMessages) {
            long seq = msg.optLong("eventSeq", 0L);
            if (seq > cursor && seq <= upperBound && me.equals(msg.optString("to"))) {
                events.put(new JSONObject().put("kind", "direct").put("id", msg.optString("id"))
                    .put("peer", msg.optString("from")).put("sender", msg.optString("fromName", "Private message"))
                    .put("text", shortText(msg.optString("text", msg.optString("caption", msg.optString("filename", "New attachment"))), 300))
                    .put("timestamp", msg.optLong("timestamp", 0L)).put("eventSeq", seq));
            }
        }
        // Advance only to the captured upper bound, never to wall-clock time. This avoids
        // dropping a message that arrives while this endpoint is building its response.
        if (upperBound > cursor) {
            user.put("notificationCursorSeq", upperBound);
            saveUsers();
        }
        return json(events);
    }

    private Response handleChat(IHTTPSession session) throws Exception {
        JSONObject input = readBody(session);
        String text = safeMessageText(input.optString("text", ""), 1000000);
        if (text.trim().isEmpty()) return jsonError(Response.Status.BAD_REQUEST, "Message is empty");
        String id = input.optString("userId", "");
        JSONObject user = users.get(id);
        if (id.isEmpty() || user == null) return jsonError(Response.Status.UNAUTHORIZED, "Register before sending messages");
        String username = user.optString("name", "Guest");
        JSONObject msg = new JSONObject().put("id", UUID.randomUUID().toString()).put("type","text")
            .put("text",text).put("username",username).put("userId",id)
            .put("replyTo", input.opt("replyTo") instanceof JSONObject ? input.opt("replyTo") : JSONObject.NULL)
            .put("timestamp",System.currentTimeMillis());
        addMessage(msg); return json(new JSONObject().put("success",true).put("message",msg));
    }

    private Response editChatMessage(IHTTPSession session) throws Exception {
        JSONObject in = readBody(session);
        String id = in.optString("id", "");
        String userId = in.optString("userId", "");
        String text = safeMessageText(in.optString("text", ""), 1000000);
        if (id.isEmpty() || userId.isEmpty() || text.trim().isEmpty())
            return jsonError(Response.Status.BAD_REQUEST, "Message ID and text are required");
        for (JSONObject msg : messages) {
            if (id.equals(msg.optString("id")) && userId.equals(msg.optString("userId"))) {
                msg.put("text", text);
                msg.put("edited", true);
                msg.put("editedAt", System.currentTimeMillis()); touchSync(msg);
                saveArray(messagesFile, messages);
                return json(new JSONObject().put("success", true).put("message", msg));
            }
        }
        return jsonError(Response.Status.NOT_FOUND, "Message not found or not yours");
    }
    private Response sendDirectMessage(IHTTPSession session) throws Exception {
        JSONObject in = readBody(session);
        String from = in.optString("from",""), to = in.optString("to",""), text = safeMessageText(in.optString("text",""),1000000);
        if (from.isEmpty() || to.isEmpty() || from.equals(to) || text.trim().isEmpty()) return jsonError(Response.Status.BAD_REQUEST,"Valid sender, recipient and message are required");
        JSONObject sender = users.get(from), recipient = users.get(to);
        if (sender == null || recipient == null) return jsonError(Response.Status.NOT_FOUND,"User not found");
        JSONObject msg = new JSONObject().put("id",UUID.randomUUID().toString()).put("from",from).put("to",to)
            .put("fromName",sender.optString("name","User")).put("text",text).put("timestamp",System.currentTimeMillis());
        if (in.opt("replyTo") instanceof JSONObject) msg.put("replyTo", in.opt("replyTo"));
        synchronized (eventSequence) {
            stampEventSequence(msg);
            directMessages.add(msg); trim(directMessages,1000); saveArray(dmFile,directMessages);
        }
        return json(new JSONObject().put("success",true).put("message",msg));
    }
    private Response listDirectMessages(IHTTPSession session) throws Exception {
        String me = session.getParms().get("me"), peer = session.getParms().get("peer");
        if (me == null || peer == null) return jsonError(Response.Status.BAD_REQUEST,"me and peer are required");
        if (!users.containsKey(me)) return jsonError(Response.Status.UNAUTHORIZED,"Register before loading private messages");
        JSONArray arr = new JSONArray();
        for (JSONObject msg : directMessages) {
            String from=msg.optString("from"), to=msg.optString("to");
            if ((from.equals(me)&&to.equals(peer))||(from.equals(peer)&&to.equals(me))) arr.put(previewOf(msg));
        }
        return json(arr);
    }

    private Response editDirectMessage(IHTTPSession session) throws Exception {
        JSONObject in = readBody(session);
        String id = in.optString("id", "");
        String from = in.optString("from", "");
        String text = safeMessageText(in.optString("text", ""), 1000000);
        if (id.isEmpty() || from.isEmpty() || text.trim().isEmpty())
            return jsonError(Response.Status.BAD_REQUEST, "Message ID and text are required");
        for (JSONObject msg : directMessages) {
            if (id.equals(msg.optString("id")) && from.equals(msg.optString("from"))) {
                msg.put("text", text);
                msg.put("edited", true);
                msg.put("editedAt", System.currentTimeMillis()); touchSync(msg);
                saveArray(dmFile, directMessages);
                return json(new JSONObject().put("success", true).put("message", msg));
            }
        }
        return jsonError(Response.Status.NOT_FOUND, "Message not found or not yours");
    }

    private Response exportChat() throws Exception {
        StringBuilder out = new StringBuilder("eShareX General Chat\n");
        for (JSONObject m : messages) {
            out.append(new java.util.Date(m.optLong("timestamp"))).append("  ")
                .append(m.optString("username")).append(": ")
                .append(m.optString("text", m.optString("caption", "[file]"))).append("\n");
        }
        Response r = newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", out.toString());
        r.addHeader("Content-Disposition", "attachment; filename=\"esharex-chat.txt\"");
        addCors(r);
        return r;
    }

    private Response exportDirectMessages(IHTTPSession session) throws Exception {
        String me = session.getParms().get("me");
        String peer = session.getParms().get("peer");
        if (me == null || peer == null) {
            return jsonError(Response.Status.BAD_REQUEST, "me and peer are required");
        }
        StringBuilder out = new StringBuilder("eShareX Private Conversation\n");
        for (JSONObject m : directMessages) {
            String from = m.optString("from");
            String to = m.optString("to");
            if ((from.equals(me) && to.equals(peer)) || (from.equals(peer) && to.equals(me))) {
                out.append(new java.util.Date(m.optLong("timestamp"))).append("  ")
                    .append(m.optString("fromName", "Member")).append(": ")
                    .append(m.optString("text")).append("\n");
            }
        }
        Response r = newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", out.toString());
        r.addHeader("Content-Disposition", "attachment; filename=\"esharex-private-chat.txt\"");
        addCors(r);
        return r;
    }

    private static final long MAX_UPLOAD_BYTES = 100L * 1024L * 1024L;
    private Response handleUpload(IHTTPSession session) throws Exception {
        String lengthHeader = session.getHeaders().get("content-length");
        if (lengthHeader != null) { try { if (Long.parseLong(lengthHeader) > MAX_UPLOAD_BYTES + 1024L * 1024L) return jsonError(Response.Status.BAD_REQUEST, "File exceeds the 100 MB limit"); } catch (NumberFormatException ignored) {} }
        Map<String,String> files = new HashMap<>(); session.parseBody(files);
        Map<String,List<String>> params=session.getParameters(); String temp=files.get("file");
        if(temp==null) return jsonError(Response.Status.BAD_REQUEST,"No file received");
        File tempFile = new File(temp);
        if (!tempFile.isFile()) return jsonError(Response.Status.BAD_REQUEST,"Uploaded file is unavailable");
        if (tempFile.length() > MAX_UPLOAD_BYTES) return jsonError(Response.Status.BAD_REQUEST,"File exceeds the 100 MB limit");
        String userId = safeText(first(params,"userId"),80);
        JSONObject registeredUser = users.get(userId);
        if (userId.isEmpty() || registeredUser == null) return jsonError(Response.Status.UNAUTHORIZED,"Register before uploading files");
        String to=first(params,"to"), from=first(params,"from");
        if (to != null || from != null) {
            if (to == null || from == null || !from.equals(userId) || !users.containsKey(to)) return jsonError(Response.Status.NOT_FOUND,"Private chat user not found");
        }
        String original=first(params,"file"); if(original==null||original.trim().isEmpty()) original="shared-file";
        original=new File(original.replace('\\','/')).getName().replaceAll("[^A-Za-z0-9._ -]","_");
        String ext=""; int dot=original.lastIndexOf('.'); if(dot>=0&&dot<original.length()-1) ext=original.substring(dot);
        String stored=UUID.randomUUID()+ext; File destination=new File(uploadsDir,stored);
        try(InputStream in=new FileInputStream(temp); FileOutputStream out=new FileOutputStream(destination)){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
        if (destination.length() > MAX_UPLOAD_BYTES) { destination.delete(); return jsonError(Response.Status.BAD_REQUEST,"File exceeds the 100 MB limit"); }
        String mime=first(params,"mimeType"); if(mime==null||mime.isEmpty())mime=first(params,"file.type"); if(mime==null||mime.isEmpty())mime="application/octet-stream";
        JSONObject msg=new JSONObject().put("id",UUID.randomUUID().toString()).put("type","file").put("url","/uploads/"+stored+"?filename="+java.net.URLEncoder.encode(original,"UTF-8"))
            .put("filename",original).put("mime",mime).put("username",safeText(firstText(params,"username"),32))
            .put("userId",safeText(first(params,"userId"),80)).put("caption",safeMessageText(firstText(params,"caption"),5000))
            .put("fileSize",destination.length()).put("timestamp",System.currentTimeMillis());
        int mediaW=parseDim(first(params,"mediaW")), mediaH=parseDim(first(params,"mediaH"));
        if (mediaW > 0 && mediaH > 0) msg.put("w", mediaW).put("h", mediaH);
        String reply=firstText(params,"replyTo"); if(reply!=null)try{msg.put("replyTo",new JSONObject(reply));}catch(Exception ignored){}
        if(to!=null && from!=null) {
            JSONObject sender=users.get(from), recipient=users.get(to);
            msg.put("from",from).put("to",to).put("fromName",sender.optString("name","User"));
            synchronized (eventSequence) {
                stampEventSequence(msg);
                directMessages.add(msg);trim(directMessages,1000);saveArray(dmFile,directMessages);
            }
        } else addMessage(msg);
        return json(new JSONObject().put("success",true).put("message",msg));
    }
    // ---------- phone-to-phone sync: every phone keeps its own copy of the chat ----------
    File uploadsDirectory() { return uploadsDir; }

    private void initSyncSeq() {
        long next = 0L;
        for (JSONObject m : messages) next = Math.max(next, m.optLong("syncSeq", 0L));
        for (JSONObject m : directMessages) next = Math.max(next, m.optLong("syncSeq", 0L));
        for (JSONObject m : messages) if (!m.has("syncSeq")) { try { m.put("syncSeq", ++next); } catch (Exception ignored) {} }
        for (JSONObject m : directMessages) if (!m.has("syncSeq")) { try { m.put("syncSeq", ++next); } catch (Exception ignored) {} }
        syncCounter.set(next);
    }

    private void touchSync(JSONObject m) {
        try { m.put("syncSeq", syncCounter.incrementAndGet()); } catch (Exception ignored) {}
        bumpChange();
    }

    /** Wakes every waiting client (long-poll) and lets the service push the change to nearby phones. */
    private void bumpChange() {
        synchronized (changeLock) { changeToken++; changeLock.notifyAll(); }
        Runnable l = changeListener;
        if (l != null && !merging) { try { l.run(); } catch (Exception ignored) {} }
    }

    private Response waitForChange(IHTTPSession session) throws Exception {
        long since = -1L;
        try { since = Long.parseLong(session.getParms().getOrDefault("since", "-1")); } catch (Exception ignored) {}
        long deadline = System.currentTimeMillis() + 25000L;
        long token;
        synchronized (changeLock) {
            while (changeToken == since) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0L) break;
                try { changeLock.wait(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            token = changeToken;
        }
        return json(new JSONObject().put("token", token));
    }

    private Response syncExport(IHTTPSession session) throws Exception {
        long since = 0L;
        try { since = Long.parseLong(session.getParms().getOrDefault("since", "0")); } catch (Exception ignored) {}
        long groupSince = -1L;
        try { groupSince = Long.parseLong(session.getParms().getOrDefault("groupSince", "-1")); } catch (Exception ignored) {}
        long maxSeq = syncCounter.get();
        JSONArray general = new JSONArray(), direct = new JSONArray(), people = new JSONArray();
        if (groupSince >= 0L) for (JSONObject m : messages) if (m.optLong("syncSeq", 0L) > groupSince) general.put(m);
        for (JSONObject m : directMessages) if (m.optLong("syncSeq", 0L) > since) direct.put(m);
        for (JSONObject u : users.values()) people.put(u);
        String deviceId = context.getSharedPreferences("esharex_identity", Context.MODE_PRIVATE).getString("device_id", "");
        return json(new JSONObject().put("deviceId", deviceId).put("hostSince", PairingCode.since(context)).put("maxSeq", maxSeq)
            .put("messages", general).put("directMessages", direct).put("users", people));
    }

    /** Adds messages / edits / people that another phone has and this one does not. Never removes anything. */
    int mergeSync(JSONObject bundle) {
        int changed = 0;
        merging = true;
        try {
            synchronized (eventSequence) {
                changed += mergeMessageList(bundle.optJSONArray("messages"), messages, messagesFile);
                changed += mergeMessageList(bundle.optJSONArray("directMessages"), directMessages, dmFile);
                changed += mergeUsers(bundle.optJSONArray("users"));
            }
        } finally { merging = false; }
        return changed;
    }

    private int mergeMessageList(JSONArray incoming, List<JSONObject> target, File file) {
        if (incoming == null || incoming.length() == 0) return 0;
        java.util.Map<String, JSONObject> byId = new java.util.HashMap<>();
        for (JSONObject m : target) byId.put(m.optString("id"), m);
        int changed = 0;
        for (int i = 0; i < incoming.length(); i++) {
            JSONObject remote = incoming.optJSONObject(i);
            if (remote == null) continue;
            String id = remote.optString("id", "");
            if (id.isEmpty()) continue;
            try {
                JSONObject existing = byId.get(id);
                if (existing == null) {
                    JSONObject copy = new JSONObject(remote.toString());
                    copy.remove("eventSeq");
                    copy.remove("syncSeq");
                    stampEventSequence(copy);                      // new local event number + sync number
                    long ts = copy.optLong("timestamp", 0L);
                    int index = target.size();
                    while (index > 0 && target.get(index - 1).optLong("timestamp", 0L) > ts) index--;
                    target.add(index, copy);
                    byId.put(id, copy);
                    changed++;
                } else if (remote.optLong("editedAt", 0L) > existing.optLong("editedAt", 0L)) {
                    existing.put("text", remote.opt("text"));
                    existing.put("edited", true);
                    existing.put("editedAt", remote.optLong("editedAt", 0L));
                    touchSync(existing);
                    changed++;
                }
            } catch (Exception ignored) {}
        }
        if (changed > 0) { trim(target, 500); saveArray(file, target); }
        return changed;
    }

    private int mergeUsers(JSONArray incoming) {
        if (incoming == null) return 0;
        int changed = 0;
        for (int i = 0; i < incoming.length(); i++) {
            JSONObject remote = incoming.optJSONObject(i);
            if (remote == null) continue;
            String id = remote.optString("id", "");
            if (id.isEmpty() || id.matches("user-[0-9a-f]{64}")) continue;     // old username-based identities are not shared
            try {
                JSONObject existing = users.get(id);
                if (existing == null) { users.put(id, new JSONObject(remote.toString())); changed++; }
                else if (remote.optLong("lastSeen", 0L) > existing.optLong("lastSeen", 0L)) { existing.put("lastSeen", remote.optLong("lastSeen", 0L)); changed++; }
            } catch (Exception ignored) {}
        }
        if (changed > 0) { usersDirty = true; bumpChange(); }
        return changed;
    }

    private void addMessage(JSONObject msg){
        synchronized (eventSequence) {
            stampEventSequence(msg);
            messages.add(msg);trim(messages,500);saveArray(messagesFile,messages);
        }
    }
    private void stampEventSequence(JSONObject msg) {
        if (msg == null || msg.has("eventSeq")) return;
        try { msg.put("eventSeq", eventSequence.incrementAndGet()); touchSync(msg); }
        catch (Exception ignored) {}
    }
    private long currentEventSequence() {
        synchronized (eventSequence) { return eventSequence.get(); }
    }
    private void trim(List<JSONObject> list,int max){while(list.size()>max)list.remove(0);}
    private JSONArray arrayCopy(List<JSONObject> list){JSONArray a=new JSONArray();for(JSONObject o:list)a.put(o);return a;}

    private static final int PREVIEW_LIMIT = 4000;
    /** Lists carry only the first part of a very long message (keeps polling fast); Read more loads the rest. */
    private JSONObject previewOf(JSONObject msg) {
        String text = msg.optString("text", "");
        if (text.length() <= PREVIEW_LIMIT) return msg;
        try {
            JSONObject copy = new JSONObject(msg.toString());
            copy.put("text", text.substring(0, PREVIEW_LIMIT));
            copy.put("truncated", true);
            copy.put("fullLength", text.length());
            return copy;
        } catch (Exception e) { return msg; }
    }
    private JSONArray previewArray(List<JSONObject> list) { JSONArray a = new JSONArray(); for (JSONObject o : list) a.put(previewOf(o)); return a; }
    private String shortText(String v, int max) { return v != null && v.length() > max ? v.substring(0, max) : v; }

    private Response messageFull(IHTTPSession session) throws Exception {
        String id = session.getParms().getOrDefault("id", ""), me = session.getParms().getOrDefault("me", "");
        for (JSONObject msg : messages) if (id.equals(msg.optString("id"))) return json(new JSONObject().put("text", msg.optString("text", "")));
        for (JSONObject msg : directMessages) {
            if (!id.equals(msg.optString("id"))) continue;
            if (!me.equals(msg.optString("from")) && !me.equals(msg.optString("to"))) return jsonError(Response.Status.FORBIDDEN, "Not your message");
            return json(new JSONObject().put("text", msg.optString("text", "")));
        }
        return jsonError(Response.Status.NOT_FOUND, "Message not found");
    }
    /** Multipart text fields arrive in ASCII, which turns emoji and accents into "?". The page sends an extra URL-encoded copy ("<name>Enc") that keeps them. */
    private String firstText(Map<String,List<String>> p, String k) {
        String enc = first(p, k + "Enc");
        if (enc != null && !enc.isEmpty()) { try { return java.net.URLDecoder.decode(enc, "UTF-8"); } catch (Exception ignored) {} }
        return first(p, k);
    }
    private String first(Map<String,List<String>> p,String k){List<String> v=p.get(k);return v==null||v.isEmpty()?null:v.get(0);}
    private String safeMessageText(String v, int max) {
        if (v == null) return "";
        // Keep intentional line breaks and tabs; remove other control characters.
        String cleaned = v.replaceAll("[\\p{Cntrl}&&[^\\n\\r\\t]]", "").trim();
        return cleaned.length() > max ? cleaned.substring(0, max) : cleaned;
    }

    private String safeText(String v,int max){if(v==null)return "";String c=v.replaceAll("[\\p{Cntrl}]","").trim();return c.length()>max?c.substring(0,max):c;}
    private void loadArray(File f,List<JSONObject> target){try{if(f.exists()){JSONArray a=new JSONArray(readFile(f));for(int i=0;i<a.length();i++)target.add(a.getJSONObject(i));}}catch(Exception ignored){}}
    private synchronized void saveArray(File f,List<JSONObject> source){File temp=new File(f.getParentFile(),f.getName()+".tmp");try(FileOutputStream o=new FileOutputStream(temp)){o.write(arrayCopy(source).toString().getBytes("UTF-8"));o.getFD().sync();}catch(Exception ignored){temp.delete();return;}if(!temp.renameTo(f)){try(FileInputStream in=new FileInputStream(temp);FileOutputStream out=new FileOutputStream(f)){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}catch(Exception ignored){}temp.delete();}}
    private void loadUsers(){try{if(usersFile.exists()){JSONArray a=new JSONArray(readFile(usersFile));for(int i=0;i<a.length();i++){JSONObject u=a.getJSONObject(i);users.put(u.getString("id"),u);}}}catch(Exception ignored){}}
    private void migrateUsersToStableUsernameIds() {
        synchronized (users) {
            Map<String, List<JSONObject>> groups = new LinkedHashMap<>();
            Map<String, JSONObject> preserved = new LinkedHashMap<>();
            for (JSONObject user : new ArrayList<>(users.values())) {
                String normalized = normalizeUsername(user.optString("name", ""));
                if (normalized.isEmpty()) {
                    String id = user.optString("id", "");
                    if (!id.isEmpty()) preserved.put(id, user);
                } else {
                    groups.computeIfAbsent(normalized, key -> new ArrayList<>()).add(user);
                }
            }

            Map<String, String> aliases = new LinkedHashMap<>();
            for (Map.Entry<String, List<JSONObject>> entry : groups.entrySet()) {
                String stableId;
                try { stableId = stableUsernameId(entry.getKey()); }
                catch (Exception e) { continue; }
                List<JSONObject> records = entry.getValue();
                JSONObject canonical = records.get(0);
                for (JSONObject candidate : records) {
                    if (candidate.optLong("joinedAt", Long.MAX_VALUE) < canonical.optLong("joinedAt", Long.MAX_VALUE))
                        canonical = candidate;
                }
                long oldestJoin = canonical.optLong("joinedAt", System.currentTimeMillis());
                long newestSeen = canonical.optLong("lastSeen", 0L);
                for (JSONObject candidate : records) {
                    if (candidate != canonical) {
                        try { mergeReadState(canonical, candidate); } catch (Exception ignored) { }
                    }
                    oldestJoin = Math.min(oldestJoin, candidate.optLong("joinedAt", oldestJoin));
                    newestSeen = Math.max(newestSeen, candidate.optLong("lastSeen", 0L));
                }

                // JSONObject.put() declares JSONException on Android. Keep every original
                // record intact if the canonical update unexpectedly fails; never create
                // aliases for records that were not successfully migrated.
                try {
                    canonical.put("id", stableId);
                    canonical.put("joinedAt", oldestJoin);
                    canonical.put("lastSeen", newestSeen);
                } catch (org.json.JSONException migrationError) {
                    for (JSONObject record : records) {
                        String originalId = record.optString("id", "");
                        if (!originalId.isEmpty()) preserved.put(originalId, record);
                    }
                    continue;
                }

                for (JSONObject candidate : records) {
                    String oldId = candidate.optString("id", "");
                    if (!oldId.isEmpty() && !oldId.equals(stableId)) aliases.put(oldId, stableId);
                }
                preserved.put(stableId, canonical);
            }

            users.clear();
            users.putAll(preserved);
            for (Map.Entry<String, String> alias : aliases.entrySet()) {
                if (!alias.getKey().equals(alias.getValue())) {
                    try { migrateUserReferences(alias.getKey(), alias.getValue()); } catch (Exception ignored) { }
                }
            }
            if (!aliases.isEmpty()) {
                saveUsers();
                saveArray(messagesFile, messages);
                saveArray(dmFile, directMessages);
            }
        }
    }
    private volatile boolean usersDirty = false;
    private volatile long lastUsersSave = System.currentTimeMillis();
    @Override public void stop() { try { if (usersDirty) saveUsers(); } catch (Exception ignored) {} super.stop(); }
    private synchronized void saveUsers(){usersDirty=false;lastUsersSave=System.currentTimeMillis();JSONArray a=new JSONArray();for(JSONObject u:users.values())a.put(u);File temp=new File(dataDir,"users.json.tmp");try(FileOutputStream o=new FileOutputStream(temp)){o.write(a.toString().getBytes("UTF-8"));o.getFD().sync();}catch(Exception ignored){temp.delete();return;}if(!temp.renameTo(usersFile)){try(FileInputStream in=new FileInputStream(temp);FileOutputStream out=new FileOutputStream(usersFile)){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}catch(Exception ignored){}temp.delete();}}
    private String readFile(File f)throws Exception{ByteArrayOutputStream o=new ByteArrayOutputStream();try(InputStream in=new FileInputStream(f)){byte[]b=new byte[4096];int n;while((n=in.read(b))!=-1)o.write(b,0,n);}return o.toString("UTF-8");}
    // ---------- small previews: chats load a ~720px preview instead of the full photo/video ----------
    private final Object thumbLock = new Object();

    private int parseDim(String v) {
        try { int n = Integer.parseInt(v == null ? "" : v.trim()); return n >= 1 && n <= 20000 ? n : 0; } catch (Exception e) { return 0; }
    }

    private Response serveThumb(String rawName) {
        String name = rawName;
        int q = name.indexOf('?');
        if (q >= 0) name = name.substring(0, q);
        if (!name.matches("[A-Za-z0-9._-]{1,200}") || name.contains("..")) return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found");
        File original = new File(uploadsDir, name);
        if (!original.isFile()) return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found");
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        boolean video = lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm") || lower.endsWith(".3gp") || lower.endsWith(".mkv") || lower.endsWith(".m4v");
        boolean png = lower.endsWith(".png");
        boolean jpeg = lower.endsWith(".jpg") || lower.endsWith(".jpeg");
        if (!video && !png && !jpeg) return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "No preview");
        File thumb = new File(thumbsDir, name + (png ? ".png" : ".jpg"));
        try {
            synchronized (thumbLock) {
                if (!thumb.isFile() || thumb.length() == 0) {
                    android.graphics.Bitmap bmp = video ? videoFrame(original) : decodeScaled(original, 720);
                    if (bmp == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "No preview");
                    try (FileOutputStream out = new FileOutputStream(thumb)) {
                        bmp.compress(png ? android.graphics.Bitmap.CompressFormat.PNG : android.graphics.Bitmap.CompressFormat.JPEG, 82, out);
                    } finally { bmp.recycle(); }
                }
            }
            Response r = newFixedLengthResponse(Response.Status.OK, png ? "image/png" : "image/jpeg", new FileInputStream(thumb), thumb.length());
            r.addHeader("Cache-Control", "public, max-age=31536000, immutable");
            return r;
        } catch (Throwable e) {     // includes out-of-memory on very large photos
            thumb.delete();
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "No preview");
        }
    }

    private android.graphics.Bitmap decodeScaled(File file, int maxSide) {
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        int w = bounds.outWidth, h = bounds.outHeight;
        if (w <= 0 || h <= 0) return null;
        int sample = 1;
        while (w / (sample * 2) >= maxSide && h / (sample * 2) >= maxSide) sample *= 2;
        android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
        opts.inSampleSize = sample;
        android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
        if (bmp == null) return null;
        int degrees = 0;
        try {
            android.media.ExifInterface exif = new android.media.ExifInterface(file.getAbsolutePath());
            int o = exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL);
            if (o == android.media.ExifInterface.ORIENTATION_ROTATE_90) degrees = 90;
            else if (o == android.media.ExifInterface.ORIENTATION_ROTATE_180) degrees = 180;
            else if (o == android.media.ExifInterface.ORIENTATION_ROTATE_270) degrees = 270;
        } catch (Exception ignored) {}
        return scaleAndRotate(bmp, maxSide, degrees);
    }

    private android.graphics.Bitmap scaleAndRotate(android.graphics.Bitmap bmp, int maxSide, int degrees) {
        float scale = Math.min(1f, (float) maxSide / Math.max(bmp.getWidth(), bmp.getHeight()));
        if (scale >= 1f && degrees == 0) return bmp;
        android.graphics.Matrix matrix = new android.graphics.Matrix();
        if (scale < 1f) matrix.postScale(scale, scale);
        if (degrees != 0) matrix.postRotate(degrees);
        android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), matrix, true);
        if (out != bmp) bmp.recycle();
        return out;
    }

    private android.graphics.Bitmap videoFrame(File file) {
        android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            android.graphics.Bitmap frame = retriever.getFrameAtTime(200000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) frame = retriever.getFrameAtTime();
            return frame == null ? null : scaleAndRotate(frame, 720, 0);
        } catch (Exception e) { return null; }
        finally { try { retriever.release(); } catch (Exception ignored) {} }
    }

    private Response serveUpload(String name, IHTTPSession session) throws Exception {
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Bad filename");
        }
        File f = new File(uploadsDir, name);
        if (!f.isFile()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found");
        }
        String mime = mimeFor(name);
        // Only raster images and MP4 videos are rendered inline. Other uploaded
        // content is forced to download to prevent same-origin HTML/SVG script execution.
        boolean safeInline = mime.startsWith("image/") && !"image/svg+xml".equals(mime) || "video/mp4".equals(mime);
        if (!safeInline) mime = "application/octet-stream";
        long total = f.length();
        long start = 0, end = total - 1;
        boolean partial = false;
        String range = session.getHeaders().get("range");
        if (range != null && range.startsWith("bytes=") && total > 0) {
            try {
                String[] bounds = range.substring(6).split(",")[0].trim().split("-", -1);
                if (bounds[0].isEmpty()) { long n = Long.parseLong(bounds[1]); start = Math.max(0, total - n); }
                else { start = Long.parseLong(bounds[0]); if (bounds.length > 1 && !bounds[1].isEmpty()) end = Math.min(end, Long.parseLong(bounds[1])); }
                if (start > end || start >= total) {
                    Response bad = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "");
                    bad.addHeader("Content-Range", "bytes */" + total);
                    return bad;
                }
                partial = true;
            } catch (Exception ignored) { start = 0; end = total - 1; partial = false; }
        }
        FileInputStream stream = new FileInputStream(f);
        if (start > 0) { long skipped = 0; while (skipped < start) { long n = stream.skip(start - skipped); if (n <= 0) break; skipped += n; } }
        long length = end - start + 1;
        Response r = newFixedLengthResponse(partial ? Response.Status.PARTIAL_CONTENT : Response.Status.OK, mime, stream, length);
        r.addHeader("Accept-Ranges", "bytes");
        if (partial) r.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + total);
        String original = safeText(session.getParms().get("filename"), 180);
        if (original.isEmpty()) original = name;
        original = original.replaceAll("[\\\"\\r\\n]", "_");
        String disposition = safeInline ? "inline" : "attachment";
        r.addHeader("Content-Disposition", disposition + "; filename=\"" + original + "\"; filename*=UTF-8''" + java.net.URLEncoder.encode(original, "UTF-8").replace("+", "%20"));
        r.addHeader("X-Content-Type-Options", "nosniff");
        addCors(r);
        r.addHeader("Cache-Control", "public, max-age=31536000, immutable");
        return r;
    }
    private Response asset(String name,String mime)throws Exception{InputStream in=context.getAssets().open(name);Response r=newChunkedResponse(Response.Status.OK,mime,in);addCors(r);return r;}
    private Response json(Object v){Response r=newFixedLengthResponse(Response.Status.OK,"application/json; charset=utf-8",v.toString());addCors(r);return r;}
    private Response jsonError(Response.Status s,String m){
        try { return error(s,new JSONObject().put("success",false).put("error",m==null?"Request failed":m).toString()); }
        catch (Exception ignored) { return newFixedLengthResponse(s,MIME_PLAINTEXT,"Request failed"); }
    }
    private Response error(Response.Status s,String b){Response r=newFixedLengthResponse(s,"application/json; charset=utf-8",b);addCors(r);return r;}
    private void addCors(Response r){r.addHeader("Access-Control-Allow-Origin","*");r.addHeader("Access-Control-Allow-Methods","GET, POST, OPTIONS");r.addHeader("Access-Control-Allow-Headers","Content-Type");r.addHeader("Cache-Control","no-store");}
    private String getLocalIp() {
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            // Prefer Wi-Fi, hotspot and Wi-Fi Direct interfaces.
            for (NetworkInterface n : interfaces) {
                String name = n.getName().toLowerCase(Locale.ROOT);
                if (name.contains("wlan") || name.contains("ap") || name.contains("swlan") || name.contains("p2p")) {
                    String ip = ipv4For(n);
                    if (ip != null) return ip;
                }
            }
            // Fall back to a private IPv4 address; never publish loopback or link-local.
            for (NetworkInterface n : interfaces) {
                String ip = ipv4For(n);
                if (ip != null && isPrivateIPv4(ip)) return ip;
            }
            for (NetworkInterface n : interfaces) {
                String ip = ipv4For(n);
                if (ip != null) return ip;
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }
    private boolean isPrivateIPv4(String ip) {
        return ip.startsWith("10.") || ip.startsWith("192.168.") ||
            ip.matches("172\\.(1[6-9]|2[0-9]|3[01])\\..*");
    }
    private String ipv4For(NetworkInterface n){try{if(!n.isUp()||n.isLoopback())return null;for(java.net.InetAddress a:Collections.list(n.getInetAddresses()))if(!a.isLoopbackAddress()&&a instanceof Inet4Address){String ip=a.getHostAddress();if(!ip.startsWith("169.254."))return ip;}}catch(Exception ignored){}return null;}
    private String mimeFor(String p){String x=p.toLowerCase();if(x.endsWith(".html"))return"text/html; charset=utf-8";if(x.endsWith(".webmanifest")||x.endsWith(".json"))return"application/manifest+json";if(x.endsWith(".css"))return"text/css; charset=utf-8";if(x.endsWith(".js"))return"application/javascript";if(x.endsWith(".png"))return"image/png";if(x.endsWith(".jpg")||x.endsWith(".jpeg"))return"image/jpeg";if(x.endsWith(".gif"))return"image/gif";if(x.endsWith(".webp"))return"image/webp";if(x.endsWith(".svg"))return"image/svg+xml";if(x.endsWith(".ico"))return"image/x-icon";if(x.endsWith(".mp4"))return"video/mp4";if(x.endsWith(".pdf"))return"application/pdf";return"application/octet-stream";}
}
