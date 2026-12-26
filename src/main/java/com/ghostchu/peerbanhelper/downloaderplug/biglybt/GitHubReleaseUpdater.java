package com.ghostchu.peerbanhelper.downloaderplug.biglybt;

import com.biglybt.pif.PluginInterface;
import com.biglybt.pif.update.UpdatableComponent;
import com.biglybt.pif.update.Update;
import com.biglybt.pif.update.UpdateChecker;
import com.biglybt.pif.update.UpdateInstaller;
import com.biglybt.pif.utils.resourcedownloader.ResourceDownloader;
import com.biglybt.pif.utils.resourcedownloader.ResourceDownloaderAdapter;
import com.biglybt.pif.utils.resourcedownloader.ResourceDownloaderException;
import com.biglybt.pif.utils.resourcedownloader.ResourceDownloaderFactory;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

@Slf4j
public class GitHubReleaseUpdater implements UpdatableComponent {
    public static final String CONFIG_AUTO_UPDATE = "updater.autoUpdate";
    private static final String REPO = "PBH-BTN/PBH-Adapter-BiglyBT";
    private static final String LATEST_RELEASE_API = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String MANIFEST_ASSET_NAME = "update-manifest.json";
    private static final int TIMEOUT_MS = 10_000;
    private static final String[] GITHUB_MIRRORS = {
            "https://gh-proxy.com/",
            "https://gh-proxy.org/",
            "https://hk.gh-proxy.com/",
            "https://v6.gh-proxy.com/",
            "https://wget.la/"
    };

    private final PluginInterface pluginInterface;
    private volatile boolean unloaded;

    public GitHubReleaseUpdater(PluginInterface pluginInterface) {
        this.pluginInterface = pluginInterface;
    }

    public void unload() {
        this.unloaded = true;
    }

    @Override
    public String getName() {
        String name = pluginInterface.getPluginName();
        return (name == null || name.isBlank()) ? "PeerBanHelper-Adapter" : name;
    }

    @Override
    public int getMaximumCheckTime() {
        return 60;
    }

    @Override
    public void checkForUpdate(UpdateChecker checker) {
        if (unloaded || !pluginInterface.getPluginconfig().getPluginBooleanParameter(CONFIG_AUTO_UPDATE, true)) {
            checker.completed();
            return;
        }
        try {
            checker.reportProgress("Checking GitHub Releases for " + getName());
            JsonObject release = fetchJsonWithMirrors(LATEST_RELEASE_API);
            if (release == null || getBoolean(release, "draft") || getBoolean(release, "prerelease")) {
                checker.completed();
                return;
            }
            String manifestUrl = findAssetUrlByName(release, MANIFEST_ASSET_NAME);
            JsonObject manifest = manifestUrl != null ? fetchJsonWithMirrors(manifestUrl) : null;
            if (manifest != null && !isCompatible(manifest)) {
                log.info("Skipping {} update because it is not compatible with BiglyBT {} / Java {}",
                        getName(), pluginInterface.getApplicationVersion(), Runtime.version().feature());
                checker.completed();
                return;
            }

            String remoteVersion = manifest != null && getString(manifest, "version") != null
                    ? normalizeVersion(getString(manifest, "version"))
                    : normalizeVersion(getString(release, "tag_name"));
            String currentVersion = normalizeVersion(pluginInterface.getPluginVersion());
            if (remoteVersion.isEmpty() || compareVersions(remoteVersion, currentVersion) <= 0) {
                checker.completed();
                return;
            }

            String preferredJar = manifest != null ? getString(manifest, "jarFile") : null;
            String downloadUrl = preferredJar != null ? findAssetUrlByName(release, preferredJar) : null;
            if (downloadUrl == null) {
                downloadUrl = findJarAssetUrl(release);
            }
            if (downloadUrl == null) {
                checker.completed();
                return;
            }

            String htmlUrl = getString(release, "html_url");
            String[] description = buildDescription(getString(release, "body"), htmlUrl);
            ResourceDownloader rd = createDownloaderWithMirrors(downloadUrl);

            Update update = checker.addUpdate(
                    getName(),
                    description,
                    pluginInterface.getPluginVersion(),
                    remoteVersion,
                    rd,
                    Update.RESTART_REQUIRED_YES
            );
            if (htmlUrl != null && !htmlUrl.isEmpty()) {
                update.setDescriptionURL(htmlUrl);
            }

            rd.addListener(new ResourceDownloaderAdapter() {
                @Override
                public boolean completed(ResourceDownloader downloader, InputStream data) {
                    return installUpdate(update, remoteVersion, data);
                }

                @Override
                public void failed(ResourceDownloader downloader, ResourceDownloaderException e) {
                    if (!downloader.isCancelled()) {
                        log.warn("Failed to download {} update {}", getName(), remoteVersion, e);
                    }
                    update.complete(false);
                }
            });
            checker.completed();
        } catch (Throwable e) {
            log.warn("Failed to check GitHub Releases for {}", getName(), e);
            checker.setFailed(e);
        }
    }

    private boolean isCompatible(JsonObject manifest) {
        String bbtVersion = normalizeVersion(pluginInterface.getApplicationVersion());
        String minBbt = normalizeVersion(getString(manifest, "minBiglyBTVersion"));
        String maxBbt = normalizeVersion(getString(manifest, "maxBiglyBTVersion"));
        if (!minBbt.isEmpty() && !bbtVersion.isEmpty() && compareVersions(bbtVersion, minBbt) < 0) {
            return false;
        }
        if (!maxBbt.isEmpty() && !bbtVersion.isEmpty() && compareVersions(bbtVersion, maxBbt) > 0) {
            return false;
        }
        if (manifest.has("minJavaVersion") && !manifest.get("minJavaVersion").isJsonNull()) {
            try {
                int minJava = manifest.get("minJavaVersion").getAsInt();
                if (minJava > 0 && Runtime.version().feature() < minJava) {
                    return false;
                }
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    private ResourceDownloader createDownloaderWithMirrors(String directUrl) throws IOException {
        ResourceDownloaderFactory rdf = pluginInterface.getUtilities().getResourceDownloaderFactory();
        List<ResourceDownloader> candidates = new ArrayList<>(1 + GITHUB_MIRRORS.length);
        candidates.add(rdf.create(new URL(directUrl)));
        for (String mirror : GITHUB_MIRRORS) {
            candidates.add(rdf.create(new URL(mirror + directUrl)));
        }
        return rdf.getAlternateDownloader(candidates.toArray(new ResourceDownloader[0]));
    }

    private boolean installUpdate(Update update, String newVersion, InputStream data) {
        try {
            String dirPath = pluginInterface.getPluginDirectoryName();
            if (dirPath == null || dirPath.isBlank()) {
                throw new IOException("Plugin directory is unavailable");
            }
            File pluginDir = new File(dirPath);
            String targetName = pluginInterface.getPluginID() + "_" + newVersion + ".jar";
            File targetFile = new File(pluginDir, targetName);

            UpdateInstaller installer = update.getCheckInstance().createInstaller();
            installer.addResource(targetName, data);
            installer.addMoveAction(targetName, targetFile.getAbsolutePath());

            File[] existing = pluginDir.listFiles();
            if (existing != null) {
                for (File file : existing) {
                    if (file.isFile() && file.getName().endsWith(".jar") && !file.getName().equals(targetName)) {
                        installer.addRemoveAction(file.getAbsolutePath());
                    }
                }
            }
            update.complete(true);
            return true;
        } catch (Throwable e) {
            log.warn("Failed to stage {} update {}", getName(), newVersion, e);
            update.complete(false);
            return false;
        }
    }

    private JsonObject fetchJsonWithMirrors(String targetUrl) throws IOException {
        List<String> candidates = new ArrayList<>(1 + GITHUB_MIRRORS.length);
        candidates.add(targetUrl);
        for (String mirror : GITHUB_MIRRORS) {
            candidates.add(mirror + targetUrl);
        }
        IOException lastError = null;
        for (String candidate : candidates) {
            try {
                JsonObject obj = fetchJson(candidate);
                if (obj != null) {
                    return obj;
                }
                return null;
            } catch (IOException e) {
                lastError = e;
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        return null;
    }

    private JsonObject fetchJson(String urlStr) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestProperty("Accept", "application/vnd.github+json, application/json");
        conn.setRequestProperty("User-Agent", "PBH-Adapter-BiglyBT/" + pluginInterface.getPluginVersion());
        int status = conn.getResponseCode();
        if (status == HttpURLConnection.HTTP_NOT_FOUND) {
            conn.disconnect();
            return null;
        }
        if (status != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new IOException("HTTP " + status + " from " + urlStr);
        }
        try (InputStreamReader reader = new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8)) {
            JsonElement parsed = JsonParser.parseReader(reader);
            if (parsed != null && parsed.isJsonObject()) {
                return parsed.getAsJsonObject();
            }
            throw new IOException("Invalid JSON response from " + urlStr);
        } finally {
            conn.disconnect();
        }
    }

    private String findAssetUrlByName(JsonObject release, String targetName) {
        JsonArray assets = release.has("assets") && release.get("assets").isJsonArray()
                ? release.getAsJsonArray("assets")
                : null;
        if (assets == null || targetName == null) {
            return null;
        }
        for (JsonElement element : assets) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject asset = element.getAsJsonObject();
            if (targetName.equals(getString(asset, "name"))) {
                return getString(asset, "browser_download_url");
            }
        }
        return null;
    }

    private String findJarAssetUrl(JsonObject release) {
        JsonArray assets = release.has("assets") && release.get("assets").isJsonArray()
                ? release.getAsJsonArray("assets")
                : null;
        if (assets == null) {
            return null;
        }
        String fallback = null;
        String pluginIdPrefix = pluginInterface.getPluginID() + "_";
        for (JsonElement element : assets) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject asset = element.getAsJsonObject();
            String name = getString(asset, "name");
            String url = getString(asset, "browser_download_url");
            if (name == null || url == null || !name.endsWith(".jar")) {
                continue;
            }
            String lower = name.toLowerCase();
            if (lower.endsWith("-sources.jar") || lower.endsWith("-javadoc.jar") || lower.startsWith("original-")) {
                continue;
            }
            if (name.startsWith(pluginIdPrefix) || lower.contains("shaded")) {
                return url;
            }
            if (fallback == null) {
                fallback = url;
            }
        }
        return fallback;
    }

    private static String[] buildDescription(String body, String htmlUrl) {
        List<String> lines = new ArrayList<>();
        if (body != null && !body.isBlank()) {
            for (String line : body.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    lines.add(trimmed);
                }
                if (lines.size() >= 12) {
                    break;
                }
            }
        }
        if (lines.isEmpty()) {
            lines.add("New version available on GitHub Releases.");
        }
        if (htmlUrl != null && !htmlUrl.isBlank()) {
            lines.add("Release: " + htmlUrl);
        }
        return lines.toArray(new String[0]);
    }

    static String normalizeVersion(String raw) {
        if (raw == null) {
            return "";
        }
        String v = raw.trim();
        if (v.startsWith("v") || v.startsWith("V")) {
            v = v.substring(1);
        }
        return v;
    }

    static int compareVersions(String left, String right) {
        String[] a = left.split("[._-]");
        String[] b = right.split("[._-]");
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            String sa = i < a.length ? a[i] : "0";
            String sb = i < b.length ? b[i] : "0";
            int cmp = compareSegment(sa, sb);
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static int compareSegment(String sa, String sb) {
        boolean aNum = isDigits(sa);
        boolean bNum = isDigits(sb);
        if (aNum && bNum) {
            try {
                return Long.compare(Long.parseLong(sa), Long.parseLong(sb));
            } catch (NumberFormatException ignored) {
                return sa.compareTo(sb);
            }
        }
        return sa.compareToIgnoreCase(sb);
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String getString(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }

    private static boolean getBoolean(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() && obj.get(key).getAsBoolean();
    }
}
