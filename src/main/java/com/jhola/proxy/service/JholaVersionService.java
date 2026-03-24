package com.jhola.proxy.service;

import okhttp3.*;
import java.io.*;

public class JholaVersionService {

    private static final String CHROME_VER_URL = 
        "https://versionhistory.googleapis.com/v1/chrome/platforms/win/channels/stable/versions" +
        "?alt=json&orderBy=version+desc&pageSize=1&prettyPrint=false";

    private static final String EXT_UPDATE_URL = 
        "https://clients2.google.com/service/update2/crx";

    private static final String DEFAULT_PROD_VERSION = "113.0";

    public static String getChromeVer(OkHttpClient client) throws Exception {
        Request request = new Request.Builder()
            .url(CHROME_VER_URL)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36")
            .build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Chrome version request failed: " + response.code());
            }

            String body = response.body().string();
            return parseChromeVersion(body);
        }
    }

    public static String getExtVer(OkHttpClient client, String prodVersion, 
                                   String extensionId) throws Exception {

        if (prodVersion == null || prodVersion.isEmpty()) {
            prodVersion = DEFAULT_PROD_VERSION;
        }

        // Build URL with query parameters
        String query = String.format("prodversion=%s&acceptformat=crx2,crx3&x=%s",
            java.net.URLEncoder.encode(prodVersion, java.nio.charset.StandardCharsets.UTF_8),
            java.net.URLEncoder.encode("id=" + extensionId + "&uc=", 
                java.nio.charset.StandardCharsets.UTF_8));

        String url = EXT_UPDATE_URL + "?" + query;

        Request request = new Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + prodVersion + 
                ".0.0.0 Safari/537.36")
            .build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Chrome Web Store request failed: " + response.code());
            }

            String body = response.body().string();
            if (body == null || body.isEmpty()) {
                throw new IOException("Empty response from Chrome Web Store");
            }

            return parseExtensionVersion(body, extensionId);
        }
    }

    private static String parseChromeVersion(String json) throws IOException {
        String searchKey = "\"version\":\"";
        int start = json.indexOf(searchKey);
        if (start == -1) {
            throw new IOException("No version field in response");
        }

        start += searchKey.length();
        int end = json.indexOf("\"", start);
        if (end == -1) {
            throw new IOException("Malformed version field");
        }

        return json.substring(start, end);
    }

    private static String parseExtensionVersion(String xml, String expectedId) 
            throws IOException {
        String appStartTag = findTag(xml, "app");
        if (appStartTag == null) {
            throw new IOException("No <app> tag found in response");
        }

        String appId = extractAttribute(appStartTag, "appid");
        if (appId == null || !appId.equals(expectedId)) {
            throw new IOException("App ID mismatch. Expected: " + expectedId + 
                ", Got: " + appId);
        }

        int appContentStart = xml.indexOf('>', xml.indexOf(appStartTag)) + 1;
        int appContentEnd = xml.indexOf("</app>", appContentStart);
        if (appContentStart < 0 || appContentEnd < 0) {
            throw new IOException("Malformed <app> tag structure");
        }

        String appContent = xml.substring(appContentStart, appContentEnd);
        String updateCheckTag = findTag(appContent, "updatecheck");

        if (updateCheckTag == null) {
            throw new IOException("No <updatecheck> tag found inside <app>");
        }

        String version = extractAttribute(updateCheckTag, "version");

        if (version == null || version.isEmpty()) {
            String status = extractAttribute(updateCheckTag, "status");
            if (status != null && !"ok".equals(status)) {
                throw new IOException("Extension update check failed with status: " + status);
            }
            throw new IOException("No version attribute found in <updatecheck> tag. " +
                "Status: " + status);
        }

        return version;
    }

    private static String findTag(String xml, String tagName) {
        String startMarker = "<" + tagName;
        int start = xml.indexOf(startMarker);
        if (start == -1) return null;

        int end = xml.indexOf(">", start);
        if (end == -1) return null;

        return xml.substring(start, end + 1);
    }

    private static String extractAttribute(String tagContent, String attrName) {
        String[] patterns = {
            attrName + "=\"",
            attrName + "='"
        };

        for (String pattern : patterns) {
            int start = tagContent.indexOf(pattern);
            if (start >= 0) {
                start += pattern.length();
                char quoteChar = pattern.charAt(pattern.length() - 1);
                int end = tagContent.indexOf(quoteChar, start);
                if (end > start) {
                    return tagContent.substring(start, end);
                }
            }
        }
        return null;
    }
}