package com.hmdm.rest.resource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class DownloadFilesServletThrottleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private DownloadFilesServlet servlet;
    private JsonNode vector;

    @Test
    public void busyApkLimitIsOptInAndReleasesSlotsOnEarlyReturn() throws IOException {
        vector = new ObjectMapper().readTree(new File("../proto/vectors/apk-download-retry.json"));
        servlet = new DownloadFilesServlet(null, null, tmp.getRoot().getPath(), false, "");
        holdSlots(20);
        assertEquals(416, download("part.apk", true, null));
    }

    @Test
    public void brokenTransfersReleaseTheirSlotAndNeverChangeCommittedHeaders() throws IOException {
        servlet = new DownloadFilesServlet(null, null, tmp.getRoot().getPath(), false, "");
        File apk = tmp.newFile("broken.apk");
        java.nio.file.Files.write(apk.toPath(), new byte[128]);
        for (boolean committed : new boolean[]{true, false}) {
            for (int i = 0; i < 24; i++) {
                String range = i % 2 == 0 ? null : "bytes=10-";
                HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) ->
                                "Range".equals(args[0]) ? range : "1");
                int[] status = {200};
                HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{HttpServletResponse.class}, (proxy, method, args) -> {
                            if ("isCommitted".equals(method.getName())) return committed;
                            if ("reset".equals(method.getName()) && committed) throw new AssertionError("committed");
                            if ("getOutputStream".equals(method.getName())) throw new IOException("client closed");
                            if ("setStatus".equals(method.getName())) status[0] = (int) args[0];
                            return null;
                        });
                servlet.sendDownload(apk, request, response);
                assertEquals(committed ? (range == null ? 200 : 206) : 500, status[0]);
            }
        }
    }

    // Nest requests at the start of each transfer to exercise all slots without sleeps or real threads.
    private void holdSlots(int remaining) {
        if (remaining > 0) {
            assertEquals(416, download("app.apk", true, () -> holdSlots(remaining - 1)));
        } else {
            assertEquals(vector.get("busyStatus").asInt(), download("split.APK", true, null));
            assertEquals(416, download("app.apk", false, null));
            assertEquals(416, download("image.png", true, null));
        }
    }

    private int download(String name, boolean retryable, Runnable whileSending) {
        Map<String, String> headers = new HashMap<>();
        String header = vector.get("optInHeader").asText();
        String value = vector.get("optInValue").asText();
        int[] status = {0};
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) -> {
                    if (header.equals(args[0])) return retryable ? value : null;
                    assertEquals("Range", args[0]);
                    if (whileSending != null) whileSending.run();
                    return "bytes=invalid"; // Admitted requests reach range validation, then return early.
                });
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{HttpServletResponse.class}, (proxy, method, args) -> {
                    if ("setHeader".equals(method.getName())) headers.put((String) args[0], (String) args[1]);
                    if ("setStatus".equals(method.getName())) status[0] = (int) args[0];
                    return null;
                });
        servlet.sendDownload(new File(tmp.getRoot(), name), request, response);
        if (status[0] == vector.get("busyStatus").asInt()) {
            assertEquals(value, headers.get(header));
            assertEquals(vector.get("retryAfter").asText(), headers.get("Retry-After"));
            assertEquals("no-store", headers.get("Cache-Control"));
        }
        return status[0];
    }
}
