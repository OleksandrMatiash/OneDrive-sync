package com.onedrivesync.remote;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.LongConsumer;

/**
 * {@link RemoteStore} on Microsoft Graph (OneDrive for Business). Uses a recursive {@code children}
 * listing with several folders in parallel.
 */
public final class GraphStore implements RemoteStore {

    private static final int PARALLEL_FOLDERS = 8;
    private static final String SELECT = "$select=id,name,size,folder&$top=999";

    private final GraphClient client;

    public GraphStore(GraphClient client) {
        this.client = client;
    }

    /** Sends retry and throttling messages of the HTTP client to the listener (they go to the log). */
    public void setListener(com.onedrivesync.ProgressListener listener) {
        client.setListener(listener);
    }

    private record Folder(String relPath, String childrenUrl) {
    }

    @Override
    public List<Item> listRecursive(String remotePath) throws IOException {
        List<Item> result = new ArrayList<>();
        List<Folder> level = List.of(new Folder("", rootChildrenUrl(remotePath)));
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_FOLDERS);
        try {
            while (!level.isEmpty()) {
                List<Callable<List<Item>>> tasks = new ArrayList<>();
                for (Folder f : level) {
                    tasks.add(() -> listChildren(f));
                }
                List<Folder> next = new ArrayList<>();
                for (Future<List<Item>> fut : pool.invokeAll(tasks)) {
                    for (Item it : get(fut)) {
                        result.add(it);
                        if (it.folder()) {
                            next.add(new Folder(it.path(), GraphClient.BASE + "/me/drive/items/" + it.id()
                                    + "/children?" + SELECT));
                        }
                    }
                }
                level = next;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        } finally {
            pool.shutdownNow();
        }
        return result;
    }

    private static List<Item> get(Future<List<Item>> fut) throws IOException, InterruptedException {
        try {
            return fut.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException(e.getCause());
        }
    }

    private List<Item> listChildren(Folder folder) throws IOException {
        List<Item> items = new ArrayList<>();
        String url = folder.childrenUrl();
        while (url != null) {
            JsonNode page = client.getJson(url);
            if (page == null) {
                break; // the folder does not exist (yet)
            }
            for (JsonNode n : page.path("value")) {
                String name = n.path("name").asText();
                boolean isFolder = n.has("folder");
                String path = folder.relPath().isEmpty() ? name : folder.relPath() + "/" + name;
                items.add(new Item(path, isFolder, isFolder ? 0 : n.path("size").asLong(), n.path("id").asText()));
            }
            url = page.hasNonNull("@odata.nextLink") ? page.get("@odata.nextLink").asText() : null;
        }
        return items;
    }

    @Override
    public byte[] readRange(Item file, long start, int length) throws IOException {
        return client.getRange(GraphClient.BASE + "/me/drive/items/" + file.id() + "/content", start, length);
    }

    @Override
    public InputStream openRead(Item file) throws IOException {
        return client.getStream(GraphClient.BASE + "/me/drive/items/" + file.id() + "/content");
    }

    // ---- writing ----

    /** Files below this size go up in a single PUT, larger ones through an upload session. */
    private static final long SMALL_LIMIT = 4L * 1024 * 1024;
    /** Upload fragment size: 5 MiB, a multiple of 320 KiB as Graph requires. Small enough for smooth progress. */
    private static final int FRAGMENT = 16 * 320 * 1024;
    private static final String JSON_TYPE = "application/json";

    private final Map<String, String> folderIds = new HashMap<>();
    private String rootId;

    private static String itemUrl(String id) {
        return GraphClient.BASE + "/me/drive/items/" + id;
    }

    private static String enc(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String rootId() throws IOException {
        if (rootId == null) {
            JsonNode n = client.getJson(GraphClient.BASE + "/me/drive/root?$select=id");
            if (n == null) {
                throw new IOException("Cannot read the OneDrive root");
            }
            rootId = n.get("id").asText();
        }
        return rootId;
    }

    @Override
    public synchronized String ensureFolder(String remotePath) throws IOException {
        String parentId = rootId();
        StringBuilder built = new StringBuilder();
        for (String seg : remotePath.replace('\\', '/').split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            built.append('/').append(seg.toLowerCase(Locale.ROOT));
            String id = folderIds.get(built.toString());
            if (id == null) {
                id = createOrGetFolder(parentId, seg);
                folderIds.put(built.toString(), id);
            }
            parentId = id;
        }
        return parentId;
    }

    private String createOrGetFolder(String parentId, String name) throws IOException {
        byte[] body = GraphClient.jsonBytes(Map.of("name", name, "folder", Map.of(),
                "@microsoft.graph.conflictBehavior", "fail"));
        GraphClient.Reply r = client.request("POST", itemUrl(parentId) + "/children", body, JSON_TYPE, Map.of(), true);
        if (r.ok()) {
            return r.json().get("id").asText();
        }
        if (r.status() == 409) { // it exists already
            JsonNode n = client.getJson(itemUrl(parentId) + ":/" + enc(name));
            if (n != null) {
                return n.get("id").asText();
            }
        }
        throw r.error("Creating folder " + name);
    }

    @Override
    public void createFile(String folderId, String name, long size, InputStream data, LongConsumer onBytes)
            throws IOException {
        // The name carries size, timestamp and hash, so an item with this name holds exactly this content.
        // "replace" (not "fail") is therefore safe, and it is needed: an upload that was aborted or killed
        // can leave an invisible placeholder under the name, which makes "fail" answer 409 nameAlreadyExists.
        String base = itemUrl(folderId) + ":/" + enc(name) + ":";
        if (size < SMALL_LIMIT) {
            putSmall(base + "/content?@microsoft.graph.conflictBehavior=replace", size, data, onBytes, true);
            return;
        }
        try {
            uploadSession(base + "/createUploadSession", "replace", size, data, onBytes, true);
        } catch (NameTakenException e) {
            // still refused: find whatever holds the name and upload over it by id
            JsonNode existing = client.getJson(itemUrl(folderId) + ":/" + enc(name) + "?$select=id");
            if (existing == null || !existing.hasNonNull("id")) {
                throw e;
            }
            uploadSession(itemUrl(existing.get("id").asText()) + "/createUploadSession", "replace", size, data,
                    onBytes, false);
        }
    }

    /** The server refused to create the upload session because the name is taken (HTTP 409). */
    private static final class NameTakenException extends IOException {
        NameTakenException(String message) {
            super(message);
        }
    }

    @Override
    public void replaceContent(Item file, long size, InputStream data, LongConsumer onBytes) throws IOException {
        if (size < SMALL_LIMIT) {
            putSmall(itemUrl(file.id()) + "/content", size, data, onBytes, false);
        } else {
            uploadSession(itemUrl(file.id()) + "/createUploadSession", "replace", size, data, onBytes, false);
        }
    }

    private void putSmall(String url, long size, InputStream data, LongConsumer onBytes, boolean isNew)
            throws IOException {
        byte[] bytes = data.readAllBytes();
        if (bytes.length != size) {
            throw new IOException("Expected " + size + " bytes but the source gave " + bytes.length);
        }
        GraphClient.Reply r = client.request("PUT", url, bytes, "application/octet-stream", Map.of(), true);
        if (!r.ok()) {
            throw r.error("Upload");
        }
        verifyStored(r, size, isNew);
        onBytes.accept(size);
    }

    /**
     * Checks the item that the server created or updated: its stored size must be what was sent. A file
     * with the wrong size is removed (when it is new), so that it is never mistaken for a finished upload.
     */
    private void verifyStored(GraphClient.Reply reply, long expected, boolean isNew) throws IOException {
        JsonNode item = reply.json();
        if (item == null || !item.hasNonNull("size")) {
            return; // the server did not say; the next scan compares the stored size with the name anyway
        }
        long stored = item.get("size").asLong();
        if (stored == expected) {
            return;
        }
        if (isNew && item.hasNonNull("id")) {
            try {
                client.request("DELETE", itemUrl(item.get("id").asText()), null, null, Map.of(), true);
            } catch (IOException ignored) {
                // the next scan notices the wrong size and plans the file again
            }
        }
        throw new IOException("OneDrive stored " + stored + " bytes instead of " + expected);
    }

    private void uploadSession(String createUrl, String conflictBehavior, long size, InputStream data,
                               LongConsumer onBytes, boolean isNew) throws IOException {
        byte[] body = GraphClient.jsonBytes(Map.of("item", Map.of("@microsoft.graph.conflictBehavior", conflictBehavior)));
        GraphClient.Reply session = client.request("POST", createUrl, body, JSON_TYPE, Map.of(), true);
        if (!session.ok()) {
            if (session.status() == 409) {
                throw new NameTakenException(session.error("Creating the upload session").getMessage());
            }
            throw session.error("Creating the upload session");
        }
        String uploadUrl = session.json().get("uploadUrl").asText();
        try {
            long offset = 0;
            GraphClient.Reply last = null;
            while (offset < size) {
                int len = (int) Math.min(FRAGMENT, size - offset);
                byte[] fragment = data.readNBytes(len);
                if (fragment.length != len) {
                    throw new IOException("The source ended early (expected " + size + " bytes)");
                }
                String range = "bytes " + offset + "-" + (offset + len - 1) + "/" + size;
                // the upload URL is pre-authenticated: no Authorization header
                GraphClient.Reply r = client.request("PUT", uploadUrl, fragment, "application/octet-stream",
                        Map.of("Content-Range", range), false);
                if (!r.ok()) {
                    throw r.error("Uploading a fragment");
                }
                last = r;
                offset += len;
                onBytes.accept(len);
            }
            if (data.read() != -1) {
                throw new IOException("The source is longer than announced (" + size + " bytes)");
            }
            // The last fragment's answer describes the finished item: only now is the file complete.
            if (last != null) {
                verifyStored(last, size, isNew);
            }
        } catch (IOException | RuntimeException e) {
            cancelSession(uploadUrl);
            throw e;
        }
    }

    /**
     * Cancels an unfinished upload session so that no placeholder stays behind. On an abort the calling
     * thread is interrupted, which would make any HTTP call fail at once, so the request goes through a
     * helper thread. It waits a few seconds at most; a session that is not cancelled expires by itself, and
     * the next upload replaces whatever placeholder is left.
     */
    private void cancelSession(String uploadUrl) {
        Thread helper = new Thread(() -> {
            try {
                client.request("DELETE", uploadUrl, null, null, Map.of(), false);
            } catch (IOException | RuntimeException ignored) {
                // best effort
            }
        }, "cancel-upload-session");
        helper.setDaemon(true);
        helper.start();
        boolean interrupted = Thread.interrupted(); // clear the flag so join() can wait
        try {
            helper.join(3000);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void rename(Item item, String newName) throws IOException {
        patch(item.id(), Map.of("name", newName), "Rename");
    }

    @Override
    public void moveAndRename(Item file, String destFolderId, String newName) throws IOException {
        patch(file.id(), Map.of("parentReference", Map.of("id", destFolderId), "name", newName), "Move");
    }

    private void patch(String id, Map<String, Object> body, String what) throws IOException {
        GraphClient.Reply r = client.request("PATCH", itemUrl(id), GraphClient.jsonBytes(body), JSON_TYPE, Map.of(), true);
        if (!r.ok()) {
            throw r.error(what);
        }
    }

    @Override
    public void delete(Item item) throws IOException {
        GraphClient.Reply r = client.request("DELETE", itemUrl(item.id()), null, null, Map.of(), true);
        if (!r.ok() && r.status() != 404) {
            throw r.error("Delete");
        }
    }

    static String rootChildrenUrl(String remotePath) {
        StringBuilder enc = new StringBuilder();
        for (String seg : remotePath.replace('\\', '/').split("/")) {
            if (!seg.isEmpty()) {
                enc.append('/').append(URLEncoder.encode(seg, StandardCharsets.UTF_8).replace("+", "%20"));
            }
        }
        return enc.length() == 0
                ? GraphClient.BASE + "/me/drive/root/children?" + SELECT
                : GraphClient.BASE + "/me/drive/root:" + enc + ":/children?" + SELECT;
    }
}
