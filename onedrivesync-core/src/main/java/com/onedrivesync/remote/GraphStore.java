package com.onedrivesync.remote;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
