package com.walkman.cdplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Multi-Source CD Metadata & HD Cover Art Engine:
 * - Auto DiscID lookup:
 *   1. MusicBrainz DiscID API (exact TOC match + exact multi-disc matching via discs[].id)
 *   2. Gnudb CDDB (FreeDB successor) fallback for older Chinese/Japanese/indie discs
 * - Cover Art lookup chain (re-encoded as <= 800px Baseline JPEG for 100% Sony Walkman compatibility):
 *   1. Apple iTunes CDN
 *   2. NetEase Cloud Music (网易云音乐)
 *   3. Deezer Public API
 *   4. Cover Art Archive
 * - Manual Keyword Search: Apple iTunes -> NetEase Cloud Music -> Deezer
 */
public class MusicBrainzLookup {

    private static final String TAG = "MusicBrainzLookup";
    private static final Object MB_RATE_LOCK = new Object();
    private static long lastMbRequestMs = 0L;
    private static volatile String discogsToken = "";

    public static void setDiscogsToken(String token) {
        discogsToken = (token != null) ? token.trim() : "";
    }

    public static boolean hasDiscogsToken() {
        return discogsToken != null && !discogsToken.isEmpty();
    }

    public static class AlbumMetadata {
        public String discId = "";
        public String albumTitle = "";
        public String albumArtist = "";
        public String year = "";
        public String releaseId = "";
        public String sourceLabel = "";
        public String editionNotes = "";
        public int discNumber = 1;
        public int discCount = 1;
        public Map<Integer, String> trackTitles = new HashMap<>();
        public byte[] coverJpegBytes;
        public Bitmap coverBitmap;
        public int coverWidth = 0;
        public int coverHeight = 0;
    }

    public static String computeDiscId(UsbScsiCdDrive.CdToc toc) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.US, "%02X", toc.firstTrack));
            sb.append(String.format(Locale.US, "%02X", toc.lastTrack));
            sb.append(String.format(Locale.US, "%08X", toc.leadOutLba + 150));

            Map<Integer, Integer> offsetMap = new HashMap<>();
            for (UsbScsiCdDrive.CdTrack tr : toc.tracks) {
                offsetMap.put(tr.trackNumber, tr.startLba + 150);
            }
            for (int i = 1; i <= 99; i++) {
                Integer off = offsetMap.get(i);
                sb.append(String.format(Locale.US, "%08X", off != null ? off : 0));
            }

            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest(sb.toString().getBytes(StandardCharsets.US_ASCII));
            String b64 = Base64.encodeToString(digest, Base64.NO_WRAP);
            return b64.replace('+', '.').replace('/', '_').replace('=', '-');
        } catch (Throwable t) {
            return "";
        }
    }

    public static AlbumMetadata lookup(Context ctx, UsbScsiCdDrive.CdToc toc, boolean forceRefresh) {
        String discId = computeDiscId(toc);
        if (!forceRefresh && ctx != null && !discId.isEmpty()) {
            AlbumMetadata cached = loadFromCache(ctx, discId);
            if (cached != null) {
                return cached;
            }
        }
        AlbumMetadata meta = lookupOnline(toc, discId);
        if (ctx != null && !discId.isEmpty() && (!meta.albumTitle.isEmpty() || meta.coverJpegBytes != null)) {
            saveToCache(ctx, meta);
        }
        return meta;
    }

    public static void saveManualToCache(Context ctx, AlbumMetadata meta) {
        if (ctx != null && meta != null && !meta.discId.isEmpty()) {
            saveToCache(ctx, meta);
        }
    }

    private static AlbumMetadata lookupOnline(UsbScsiCdDrive.CdToc toc, String discId) {
        AlbumMetadata meta = new AlbumMetadata();
        meta.discId = discId;
        if (meta.discId.isEmpty()) return meta;

        // 1. Primary DiscID source: MusicBrainz (with retry on HTTP 503)
        String mbUrl = "https://musicbrainz.org/ws/2/discid/" + meta.discId
                + "?inc=recordings+artists&fmt=json";
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(mbUrl).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", "WalkmanCD/2.4 (walkman-cd@local)");
                conn.setRequestProperty("Accept", "application/json");
                int code = conn.getResponseCode();
                if (code == 200) {
                    String jsonStr = readAllUtf8(conn.getInputStream());
                    parseMusicBrainzJson(jsonStr, toc, meta);
                    if (!meta.albumTitle.isEmpty()) meta.sourceLabel = "MusicBrainz";
                    break;
                } else if (code == 503 && attempt == 0) {
                    Thread.sleep(1500);
                } else {
                    Log.w(TAG, "MusicBrainz HTTP " + code + " for discId=" + meta.discId);
                    break;
                }
            } catch (Throwable t) {
                Log.w(TAG, "MusicBrainz lookup error: " + t.getMessage());
                break;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        // 2. Secondary DiscID source: Gnudb (CDDB / FreeDB) for discs missing from MusicBrainz
        if (meta.albumTitle.isEmpty()) {
            lookupViaGnudb(toc, meta);
        }

        // 3. Multi-source HD Cover Art chain: iTunes -> NetEase -> Deezer -> Cover Art Archive
        if (!meta.albumTitle.isEmpty()) {
            String query = meta.albumArtist.isEmpty()
                    ? meta.albumTitle : (meta.albumTitle + " " + meta.albumArtist);
            fetchCoverMultiSource(query, meta);
        }

        if (meta.coverBitmap == null && !meta.releaseId.isEmpty()) {
            fetchCoverViaArchive(meta.releaseId, meta);
        }

        return meta;
    }

    public interface SearchProgressListener {
        void onStep(String message);
    }

    public static class SearchCandidate {
        public String source = "";        // "MusicBrainz", "Apple iTunes", "网易云音乐", "Deezer"
        public String id = "";            // MB release UUID / iTunes collectionId / etc.
        public String title = "";
        public String artist = "";
        public String year = "";
        public int trackCount = 0;
        public String coverUrl = "";
        public Bitmap thumbBitmap;
        public boolean exactTrackMatch = false;
        public AlbumMetadata prefetchedMeta;
    }

    public static void clearCacheForDisc(Context ctx, String discId) {
        if (ctx == null || discId == null || discId.isEmpty()) return;
        try {
            File dir = new File(ctx.getFilesDir(), "cd_meta_cache");
            String safeId = discId.replaceAll("[^A-Za-z0-9._-]", "_");
            new File(dir, safeId + ".json").delete();
            new File(dir, safeId + ".jpg").delete();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Prefetches Discogs release detail (track count + edition notes + full metadata) in background
     * so Discogs cards can display live "✓ 音轨数吻合" badges AND open Preview instantaneously!
     */
    public static boolean prefetchDiscogsTrackCount(SearchCandidate c, UsbScsiCdDrive.CdToc toc) {
        if (c == null || !"Discogs".equals(c.source) || c.id == null || c.id.isEmpty()) return false;
        if (c.prefetchedMeta != null) return true;
        AlbumMetadata meta = importFromDiscogsRelease(c.id, toc, null, false);
        if (meta != null && (!meta.albumTitle.isEmpty() || !meta.trackTitles.isEmpty())) {
            c.prefetchedMeta = meta;
            c.trackCount = meta.trackTitles.size();
            int expected = (toc != null) ? toc.tracks.size() : -1;
            c.exactTrackMatch = (expected > 0 && c.trackCount == expected);
            return true;
        }
        return false;
    }

    public static Bitmap loadThumbnailForCandidate(SearchCandidate c) {
        if (c == null) return null;
        if (c.coverUrl != null && !c.coverUrl.isEmpty()) {
            return downloadThumb(c.coverUrl);
        }
        if ("MusicBrainz".equals(c.source) && !c.title.isEmpty()) {
            String q = c.artist.isEmpty() ? c.title : (c.title + " " + c.artist);
            String foundUrl = findQuickCoverUrl(q);
            if (foundUrl != null) {
                c.coverUrl = foundUrl;
                return downloadThumb(foundUrl);
            }
        }
        return null;
    }

    public static List<SearchCandidate> searchCandidates(int mode, String primaryQuery,
                                                         String secondaryArtistOrConductor,
                                                         String labelFilter,
                                                         UsbScsiCdDrive.CdToc toc,
                                                         SearchProgressListener progress) {
        List<SearchCandidate> out = new ArrayList<>();
        String p = normalizeFuzzyText(primaryQuery);
        String s = normalizeFuzzyText(secondaryArtistOrConductor);
        String lbl = normalizeFuzzyText(labelFilter);
        if (p.isEmpty() && s.isEmpty() && lbl.isEmpty()) return out;

        String combined = (p + " " + s + (lbl.isEmpty() ? "" : (" " + lbl))).trim();
        int expectedTracks = (toc != null) ? toc.tracks.size() : -1;

        if (mode == 0) {
            // Catalog Number mode with fuzzy space/hyphen/wildcard variants
            String cleaned = cleanCatalogNumber(primaryQuery);
            String compact = cleaned.replaceAll("[\\s\\-]+", "");
            boolean hasDiscogs = hasDiscogsToken();
            if (hasDiscogs) {
                notifyStep(progress, "正在查询 Discogs 实体 CD 库 (编号 " + cleaned + ")...");
                collectDiscogsCandidates("catno=" + urlEnc(cleaned) + "&type=release&format=CD&per_page=15", expectedTracks, out);
            }
            notifyStep(progress, "正在查询 MusicBrainz 唱片编号库 (" + cleaned + ")...");
            String lucene = "catno:\"" + cleaned + "\" OR catno:\"" + compact + "\" OR catno:*" + compact + "*";
            collectMusicBrainzCandidates(lucene, expectedTracks, 15, out, progress, hasDiscogs && !out.isEmpty());
            if (out.isEmpty()) {
                notifyStep(progress, "编号库未命中，回退多源模糊搜索...");
                collectItunesCandidates(cleaned, expectedTracks, 10, out);
                collectNeteaseCandidates(cleaned, expectedTracks, 10, out);
            }
        } else if (mode == 2) {
            // Barcode mode
            String digits = primaryQuery.replaceAll("[^0-9]", "");
            if (!digits.isEmpty()) {
                boolean hasDiscogs = hasDiscogsToken();
                if (hasDiscogs) {
                    notifyStep(progress, "正在查询 Discogs CD 条形码库 (" + digits + ")...");
                    collectDiscogsCandidates("barcode=" + urlEnc(digits) + "&type=release&format=CD&per_page=12", expectedTracks, out);
                }
                notifyStep(progress, "正在查询 MusicBrainz 条形码库 (" + digits + ")...");
                collectMusicBrainzCandidates("barcode:" + digits, expectedTracks, 12, out, progress, hasDiscogs && !out.isEmpty());
            }
        } else {
            // Fine-grained + fuzzy keyword mode: show ALL possible results across all sources
            if (hasDiscogsToken()) {
                notifyStep(progress, "正在搜索 Discogs 实体 CD 库...");
                String dq = "q=" + urlEnc((p + " " + s).trim()) + "&type=release&format=CD&per_page=15";
                if (!lbl.isEmpty()) dq += "&label=" + urlEnc(lbl);
                collectDiscogsCandidates(dq, expectedTracks, out);
            }
            notifyStep(progress, "正在搜索 Apple iTunes...");
            collectItunesCandidates(combined, expectedTracks, 15, out);
            notifyStep(progress, "正在搜索 网易云音乐...");
            collectNeteaseCandidates(combined, expectedTracks, 15, out);
            notifyStep(progress, "正在搜索 Deezer...");
            collectDeezerCandidates(combined, expectedTracks, 10, out);
            notifyStep(progress, "正在快速补充 MusicBrainz...");
            String mbQuery = buildFuzzyMusicBrainzQuery(p, s, lbl);
            if (!mbQuery.isEmpty()) {
                // Fast single-attempt mode so MusicBrainz timeouts never stall multi-source search
                collectMusicBrainzCandidates(mbQuery, expectedTracks, 15, out, progress, !out.isEmpty());
            }
        }

        // Deduplicate by source + id and sort exact track-count matches to the top
        Map<String, Boolean> seen = new HashMap<>();
        List<SearchCandidate> exactList = new ArrayList<>();
        List<SearchCandidate> otherList = new ArrayList<>();
        for (SearchCandidate c : out) {
            String key = c.source + "|" + c.id + "|" + c.title;
            if (seen.containsKey(key)) continue;
            seen.put(key, Boolean.TRUE);
            if (c.exactTrackMatch) exactList.add(c);
            else otherList.add(c);
        }
        out.clear();
        out.addAll(exactList);
        out.addAll(otherList);
        return out;
    }

    private static String normalizeFuzzyText(String raw) {
        if (raw == null) return "";
        // Replace full-width spaces & punctuation with clean single spaces for tolerant matching
        String s = raw.replace('\u3000', ' ')
                .replaceAll("[《》「」【】()（）\\[\\]·•,:;：；\"'“”]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return s;
    }

    private static String buildFuzzyMusicBrainzQuery(String workOrAlbum, String artistOrConductor, String label) {
        StringBuilder sb = new StringBuilder();
        if (!workOrAlbum.isEmpty()) {
            String[] words = workOrAlbum.split("\\s+");
            StringBuilder part = new StringBuilder();
            for (String rawW : words) {
                String w = rawW.replaceAll("[^\\p{L}\\p{N}]", "");
                if (w.isEmpty()) continue;
                if (part.length() > 0) part.append(" AND ");
                part.append("release:").append(w);
                if (w.length() >= 4) part.append("~");
            }
            if (part.length() > 0) sb.append("(").append(part).append(")");
        }
        if (!artistOrConductor.isEmpty()) {
            String[] words = artistOrConductor.split("\\s+");
            StringBuilder part = new StringBuilder();
            for (String rawW : words) {
                String w = rawW.replaceAll("[^\\p{L}\\p{N}]", "");
                if (w.isEmpty()) continue;
                if (part.length() > 0) part.append(" AND ");
                part.append("artist:").append(w);
                if (w.length() >= 4) part.append("~");
            }
            if (part.length() > 0) {
                if (sb.length() > 0) sb.append(" AND ");
                sb.append("(").append(part).append(")");
            }
        }
        if (!label.isEmpty()) {
            if (sb.length() > 0) sb.append(" AND ");
            sb.append("label:\"").append(label.replace("\"", "")).append("\"");
        }
        return sb.toString();
    }

    public static AlbumMetadata resolveCandidate(SearchCandidate cand, UsbScsiCdDrive.CdToc toc,
                                                 SearchProgressListener progress) {
        AlbumMetadata meta = new AlbumMetadata();
        if (toc != null) meta.discId = computeDiscId(toc);
        if (cand == null) return meta;

        if ("Discogs".equals(cand.source) && !cand.id.isEmpty()) {
            AlbumMetadata dMeta = (cand.prefetchedMeta != null)
                    ? cand.prefetchedMeta
                    : importFromDiscogsRelease(cand.id, toc, progress, true);
            if (dMeta.coverBitmap == null && cand.coverUrl != null && !cand.coverUrl.isEmpty()) {
                notifyStep(progress, "正在下载高清封面...");
                downloadImageWithHeaders(cand.coverUrl, dMeta, true);
            }
            if (dMeta.coverBitmap == null && !dMeta.albumTitle.isEmpty()) {
                String q = dMeta.albumArtist.isEmpty() ? dMeta.albumTitle : (dMeta.albumTitle + " " + dMeta.albumArtist);
                fetchCoverMultiSource(q, dMeta);
            }
            return dMeta;
        } else if ("MusicBrainz".equals(cand.source) && !cand.id.isEmpty()) {
            notifyStep(progress, "正在从 MusicBrainz 拉取完整分乐章曲目...");
            String detailUrl = "https://musicbrainz.org/ws/2/release/" + cand.id
                    + "?inc=recordings+artists&fmt=json";
            String detailJson = httpGetMusicBrainz(detailUrl, progress, false);
            if (detailJson != null) {
                try {
                    parseSingleRelease(new JSONObject(detailJson), toc, meta);
                    meta.sourceLabel = "MusicBrainz";
                } catch (Throwable t) {
                    Log.w(TAG, "parseSingleRelease error: " + t.getMessage());
                }
            }
            if (meta.albumTitle.isEmpty()) {
                meta.albumTitle = cand.title;
                meta.albumArtist = cand.artist;
                meta.year = cand.year;
                meta.releaseId = cand.id;
                meta.sourceLabel = "MusicBrainz";
            }
            notifyStep(progress, "正在下载高清封面...");
            if (cand.coverUrl != null && !cand.coverUrl.isEmpty()) {
                downloadImage(cand.coverUrl.replace("100x100bb", "1000x1000bb"), meta);
            }
            if (meta.coverBitmap == null && !meta.albumTitle.isEmpty()) {
                String q = meta.albumArtist.isEmpty() ? meta.albumTitle : (meta.albumTitle + " " + meta.albumArtist);
                fetchCoverMultiSource(q, meta);
            }
            if (meta.coverBitmap == null && !meta.releaseId.isEmpty()) {
                fetchCoverViaArchive(meta.releaseId, meta);
            }
        } else if ("Apple iTunes".equals(cand.source)) {
            meta.albumTitle = cand.title;
            meta.albumArtist = cand.artist;
            meta.year = cand.year;
            meta.sourceLabel = "Apple iTunes";
            notifyStep(progress, "正在拉取 iTunes 曲目与高清封面...");
            if (!cand.coverUrl.isEmpty()) {
                downloadImage(cand.coverUrl.replace("100x100bb", "1000x1000bb"), meta);
            }
            try {
                long colId = Long.parseLong(cand.id);
                if (colId > 0) fetchItunesTracks(colId, toc, meta);
            } catch (Throwable ignored) {}
        } else {
            meta.albumTitle = cand.title;
            meta.albumArtist = cand.artist;
            meta.year = cand.year;
            meta.sourceLabel = cand.source;
            notifyStep(progress, "正在下载 " + cand.source + " 高清封面...");
            if (!cand.coverUrl.isEmpty()) {
                downloadImage(cand.coverUrl, meta);
            }
            // Try to supplement track titles from iTunes if available
            if (meta.trackTitles.isEmpty() && !meta.albumTitle.isEmpty()) {
                AlbumMetadata tmp = new AlbumMetadata();
                searchViaItunes(meta.albumTitle + " " + meta.albumArtist, toc, tmp);
                if (!tmp.trackTitles.isEmpty()) {
                    meta.trackTitles.putAll(tmp.trackTitles);
                }
            }
        }
        return meta;
    }

    /**
     * Imports a specific Discogs Release by numeric ID or URL (e.g. "1234567" or
     * "https://www.discogs.com/release/1234567-..."). Works even WITHOUT a Discogs token
     * for full album metadata & tracklist; with a token it also downloads the original HD scan cover.
     */
    public static AlbumMetadata importFromDiscogsRelease(String idOrUrl, UsbScsiCdDrive.CdToc toc,
                                                         SearchProgressListener progress) {
        return importFromDiscogsRelease(idOrUrl, toc, progress, true);
    }

    public static AlbumMetadata importFromDiscogsRelease(String idOrUrl, UsbScsiCdDrive.CdToc toc,
                                                         SearchProgressListener progress,
                                                         boolean downloadCover) {
        AlbumMetadata meta = new AlbumMetadata();
        if (toc != null) meta.discId = computeDiscId(toc);
        String relId = extractDiscogsReleaseId(idOrUrl);
        if (relId.isEmpty()) return meta;

        notifyStep(progress, "正在从 Discogs 拉取发行详情 (#" + relId + ")...");
        String body = httpGetDiscogs("https://api.discogs.com/releases/" + relId);
        if (body == null) return meta;

        try {
            JSONObject obj = new JSONObject(body);
            meta.releaseId = relId;
            meta.albumTitle = obj.optString("title", "").trim();
            int yr = obj.optInt("year", 0);
            if (yr > 0) meta.year = String.valueOf(yr);
            meta.sourceLabel = "Discogs (#" + relId + ")";

            // Extract edition notes & pressing identifiers (Matrix / Barcode / SPARS) to distinguish identical pressings
            StringBuilder noteSb = new StringBuilder();
            String country = obj.optString("country", "").trim();
            if (!country.isEmpty()) noteSb.append("地区: ").append(country);
            JSONArray idents = obj.optJSONArray("identifiers");
            if (idents != null) {
                for (int i = 0; i < Math.min(idents.length(), 4); i++) {
                    JSONObject idObj = idents.getJSONObject(i);
                    String tp = idObj.optString("type", "");
                    String val = idObj.optString("value", "");
                    if (!val.isEmpty() && ("Barcode".equalsIgnoreCase(tp) || "Matrix / Runout".equalsIgnoreCase(tp) || "SPARS Code".equalsIgnoreCase(tp))) {
                        if (noteSb.length() > 0) noteSb.append(" · ");
                        noteSb.append(tp).append(": ").append(val);
                    }
                }
            }
            String rawNotes = obj.optString("notes", "").trim();
            if (!rawNotes.isEmpty()) {
                String shortNotes = rawNotes.replaceAll("\\s+", " ");
                if (shortNotes.length() > 140) shortNotes = shortNotes.substring(0, 140) + "...";
                if (noteSb.length() > 0) noteSb.append("\n");
                noteSb.append(shortNotes);
            }
            meta.editionNotes = noteSb.toString();

            String artistSort = obj.optString("artists_sort", "").trim();
            if (!artistSort.isEmpty()) {
                meta.albumArtist = cleanDiscogsArtist(artistSort);
            } else {
                JSONArray arts = obj.optJSONArray("artists");
                if (arts != null && arts.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < arts.length(); i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(cleanDiscogsArtist(arts.getJSONObject(i).optString("name", "")));
                    }
                    meta.albumArtist = sb.toString().trim();
                }
            }

            // Parse tracklist (handles classical headings, sub_tracks, and multi-disc positions like "1-1", "2-1")
            JSONArray tracklist = obj.optJSONArray("tracklist");
            if (tracklist != null) {
                Map<Integer, List<String>> byDisc = new HashMap<>();
                int maxDisc = 1;
                int currentHeadingDisc = 1;
                for (int i = 0; i < tracklist.length(); i++) {
                    JSONObject item = tracklist.getJSONObject(i);
                    String type = item.optString("type_", "track");
                    String pos = item.optString("position", "").trim();
                    String title = item.optString("title", "").trim();

                    if ("heading".equalsIgnoreCase(type)) {
                        int hd = parseDiscNumberFromHeading(title);
                        if (hd > 0) currentHeadingDisc = hd;
                        continue;
                    }

                    JSONArray subTracks = item.optJSONArray("sub_tracks");
                    if (subTracks != null && subTracks.length() > 0) {
                        for (int s = 0; s < subTracks.length(); s++) {
                            JSONObject sub = subTracks.getJSONObject(s);
                            String subPos = sub.optString("position", pos).trim();
                            String subTitle = sub.optString("title", "").trim();
                            String fullTitle = title.isEmpty() ? subTitle : (title + " - " + subTitle);
                            int dNum = parseDiscNumberFromPosition(subPos, currentHeadingDisc);
                            if (dNum > maxDisc) maxDisc = dNum;
                            addDiscTrack(byDisc, dNum, fullTitle);
                        }
                    } else if (!title.isEmpty()) {
                        int dNum = parseDiscNumberFromPosition(pos, currentHeadingDisc);
                        if (dNum > maxDisc) maxDisc = dNum;
                        addDiscTrack(byDisc, dNum, title);
                    }
                }

                int chosenDisc = 1;
                if (toc != null && byDisc.size() > 1) {
                    int expected = toc.tracks.size();
                    for (Map.Entry<Integer, List<String>> e : byDisc.entrySet()) {
                        if (e.getValue().size() == expected) {
                            chosenDisc = e.getKey();
                            break;
                        }
                    }
                }
                meta.discNumber = chosenDisc;
                meta.discCount = Math.max(maxDisc, byDisc.size());
                List<String> chosenTracks = byDisc.get(chosenDisc);
                if (chosenTracks == null && !byDisc.isEmpty()) {
                    chosenTracks = byDisc.values().iterator().next();
                }
                if (chosenTracks != null) {
                    for (int t = 0; t < chosenTracks.size(); t++) {
                        meta.trackTitles.put(t + 1, chosenTracks.get(t));
                    }
                }
            }

            // Cover Art: skip during lightweight track-count prefetch; download on Preview/Import
            if (downloadCover) {
                notifyStep(progress, "正在拉取高清封面...");
                JSONArray images = obj.optJSONArray("images");
                if (images != null && images.length() > 0) {
                    String bestUri = "";
                    for (int i = 0; i < images.length(); i++) {
                        JSONObject img = images.getJSONObject(i);
                        String uri = img.optString("uri", "");
                        if ("primary".equalsIgnoreCase(img.optString("type", "")) && !uri.isEmpty()) {
                            bestUri = uri;
                            break;
                        }
                        if (bestUri.isEmpty() && !uri.isEmpty()) bestUri = uri;
                    }
                    if (!bestUri.isEmpty()) {
                        downloadImageWithHeaders(bestUri, meta, true);
                    }
                }
                if (meta.coverBitmap == null) {
                    String thumb = obj.optString("thumb", "");
                    if (!thumb.isEmpty()) {
                        downloadImageWithHeaders(thumb, meta, true);
                    }
                }
                if (meta.coverBitmap == null && !meta.albumTitle.isEmpty()) {
                    String q = meta.albumArtist.isEmpty() ? meta.albumTitle : (meta.albumTitle + " " + meta.albumArtist);
                    fetchCoverMultiSource(q, meta);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Discogs release parse error: " + t.getMessage());
        }
        return meta;
    }

    private static void collectDiscogsCandidates(String queryParams, int expectedTracks, List<SearchCandidate> out) {
        if (!hasDiscogsToken()) return;
        try {
            String body = httpGetDiscogs("https://api.discogs.com/database/search?" + queryParams);
            if (body == null) return;
            JSONArray results = new JSONObject(body).optJSONArray("results");
            if (results == null) return;
            for (int i = 0; i < results.length(); i++) {
                JSONObject item = results.getJSONObject(i);
                SearchCandidate c = new SearchCandidate();
                c.source = "Discogs";
                c.id = String.valueOf(item.optLong("id", 0));
                String fullTitle = item.optString("title", "");
                int sep = fullTitle.indexOf(" - ");
                if (sep > 0) {
                    c.artist = cleanDiscogsArtist(fullTitle.substring(0, sep).trim());
                    c.title = fullTitle.substring(sep + 3).trim();
                } else {
                    c.title = fullTitle.trim();
                }
                String yr = item.optString("year", "");
                String country = item.optString("country", "");
                String catno = item.optString("catno", "");
                String formatStr = "";
                JSONArray fmts = item.optJSONArray("format");
                if (fmts != null && fmts.length() > 0) {
                    StringBuilder fsb = new StringBuilder();
                    for (int f = 0; f < Math.min(fmts.length(), 3); f++) {
                        if (f > 0) fsb.append(", ");
                        fsb.append(fmts.optString(f, ""));
                    }
                    formatStr = fsb.toString();
                }
                String labelStr = "";
                JSONArray lbls = item.optJSONArray("label");
                if (lbls != null && lbls.length() > 0) {
                    labelStr = lbls.optString(0, "");
                }

                StringBuilder metaExtra = new StringBuilder();
                if (!yr.isEmpty()) metaExtra.append(yr);
                if (!country.isEmpty()) {
                    if (metaExtra.length() > 0) metaExtra.append(" · ");
                    metaExtra.append(country);
                }
                if (!catno.isEmpty() && !"none".equalsIgnoreCase(catno)) {
                    if (metaExtra.length() > 0) metaExtra.append(" · ");
                    metaExtra.append(catno);
                }
                if (!labelStr.isEmpty()) {
                    if (metaExtra.length() > 0) metaExtra.append(" · ");
                    metaExtra.append(labelStr);
                }
                if (!formatStr.isEmpty()) {
                    if (metaExtra.length() > 0) metaExtra.append(" [").append(formatStr).append("]");
                    else metaExtra.append(formatStr);
                }
                c.year = metaExtra.toString();
                String cov = item.optString("cover_image", item.optString("thumb", ""));
                if (!cov.isEmpty() && !cov.contains("spacer.gif")) {
                    c.coverUrl = cov;
                }
                if (!c.title.isEmpty() && !"0".equals(c.id)) out.add(c);
            }
        } catch (Throwable t) {
            Log.w(TAG, "collectDiscogsCandidates note: " + t.getMessage());
        }
    }

    private static String extractDiscogsReleaseId(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("release/(\\d+)").matcher(s);
        if (m.find()) return m.group(1);
        String digits = s.replaceAll("[^0-9]", "");
        return digits;
    }

    private static String cleanDiscogsArtist(String s) {
        return s.replaceAll("\\s*\\(\\d+\\)$", "").trim();
    }

    private static int parseDiscNumberFromHeading(String heading) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)(?:disc|cd)\\s*(\\d+)").matcher(heading);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        return -1;
    }

    private static int parseDiscNumberFromPosition(String pos, int fallback) {
        if (pos == null || pos.isEmpty()) return fallback;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(?:CD)?(\\d+)[\\-.]\\d+").matcher(pos.toUpperCase(Locale.US));
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static void addDiscTrack(Map<Integer, List<String>> byDisc, int discNum, String title) {
        List<String> list = byDisc.get(discNum);
        if (list == null) {
            list = new ArrayList<>();
            byDisc.put(discNum, list);
        }
        list.add(title);
    }

    private static String urlEnc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static String httpGetDiscogs(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(9000);
            conn.setRequestProperty("User-Agent", "WalkmanCD/2.12 +https://github.com/walkman-cd");
            if (hasDiscogsToken()) {
                conn.setRequestProperty("Authorization", "Discogs token=" + discogsToken);
            }
            if (conn.getResponseCode() == 200) {
                return readAllUtf8(conn.getInputStream());
            } else {
                Log.w(TAG, "Discogs HTTP " + conn.getResponseCode() + " for " + urlStr);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Discogs HTTP error: " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static void notifyStep(SearchProgressListener l, String msg) {
        if (l != null) l.onStep(msg);
    }

    private static void collectMusicBrainzCandidates(String luceneQuery, int expectedTracks,
                                                     int limit, List<SearchCandidate> out,
                                                     SearchProgressListener progress,
                                                     boolean fastMode) {
        try {
            String encoded = URLEncoder.encode(luceneQuery, "UTF-8");
            String url = "https://musicbrainz.org/ws/2/release/?query=" + encoded + "&fmt=json&limit=" + limit;
            String json = httpGetMusicBrainz(url, progress, fastMode);
            if (json == null) return;
            JSONArray releases = new JSONObject(json).optJSONArray("releases");
            if (releases == null) return;
            for (int i = 0; i < releases.length(); i++) {
                JSONObject rel = releases.getJSONObject(i);
                SearchCandidate c = new SearchCandidate();
                c.source = "MusicBrainz";
                c.id = rel.optString("id", "");
                c.title = rel.optString("title", "");
                String date = rel.optString("date", "");
                if (date.length() >= 4) c.year = date.substring(0, 4);

                JSONArray ac = rel.optJSONArray("artist-credit");
                if (ac != null && ac.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < ac.length(); k++) {
                        sb.append(ac.getJSONObject(k).optString("name", ""));
                        sb.append(ac.getJSONObject(k).optString("joinphrase", ""));
                    }
                    c.artist = sb.toString().trim();
                }

                JSONArray media = rel.optJSONArray("media");
                if (media != null && media.length() > 0) {
                    c.trackCount = media.getJSONObject(0).optInt("track-count", 0);
                    for (int m = 0; m < media.length(); m++) {
                        int tc = media.getJSONObject(m).optInt("track-count", 0);
                        if (expectedTracks > 0 && tc == expectedTracks) {
                            c.trackCount = tc;
                            c.exactTrackMatch = true;
                            break;
                        }
                    }
                }
                if (!c.title.isEmpty()) out.add(c);
            }
        } catch (Throwable t) {
            Log.w(TAG, "collectMusicBrainzCandidates error: " + t.getMessage());
        }
    }

    private static void collectItunesCandidates(String keyword, int expectedTracks, int limit, List<SearchCandidate> out) {
        try {
            String q = URLEncoder.encode(keyword, "UTF-8");
            String body = httpGetUtf8("https://itunes.apple.com/search?term=" + q + "&entity=album&limit=" + limit, 6000);
            if (body == null) return;
            JSONArray results = new JSONObject(body).optJSONArray("results");
            if (results == null) return;
            for (int i = 0; i < results.length(); i++) {
                JSONObject alb = results.getJSONObject(i);
                SearchCandidate c = new SearchCandidate();
                c.source = "Apple iTunes";
                c.id = String.valueOf(alb.optLong("collectionId", 0));
                c.title = alb.optString("collectionName", "");
                c.artist = alb.optString("artistName", "");
                String d = alb.optString("releaseDate", "");
                if (d.length() >= 4) c.year = d.substring(0, 4);
                c.trackCount = alb.optInt("trackCount", 0);
                c.exactTrackMatch = (expectedTracks > 0 && c.trackCount == expectedTracks);
                c.coverUrl = alb.optString("artworkUrl100", "");
                if (!c.title.isEmpty()) out.add(c);
            }
        } catch (Throwable ignored) {}
    }

    private static void collectNeteaseCandidates(String keyword, int expectedTracks, int limit, List<SearchCandidate> out) {
        try {
            String q = URLEncoder.encode(keyword, "UTF-8");
            String body = httpGetUtf8("https://music.163.com/api/search/get/web?type=10&limit=" + limit + "&s=" + q, 6000);
            if (body == null) return;
            JSONObject res = new JSONObject(body).optJSONObject("result");
            if (res == null) return;
            JSONArray albums = res.optJSONArray("albums");
            if (albums == null) return;
            for (int i = 0; i < albums.length(); i++) {
                JSONObject alb = albums.getJSONObject(i);
                SearchCandidate c = new SearchCandidate();
                c.source = "网易云音乐";
                c.id = String.valueOf(alb.optLong("id", 0));
                c.title = alb.optString("name", "");
                JSONObject art = alb.optJSONObject("artist");
                if (art != null) c.artist = art.optString("name", "");
                c.trackCount = alb.optInt("size", 0);
                c.exactTrackMatch = (expectedTracks > 0 && c.trackCount == expectedTracks);
                String pic = alb.optString("picUrl", "");
                if (!pic.isEmpty()) c.coverUrl = pic + "?param=800y800";
                if (!c.title.isEmpty()) out.add(c);
            }
        } catch (Throwable ignored) {}
    }

    private static void collectDeezerCandidates(String keyword, int expectedTracks, int limit, List<SearchCandidate> out) {
        try {
            String q = URLEncoder.encode(keyword, "UTF-8");
            String body = httpGetUtf8("https://api.deezer.com/search/album?limit=" + limit + "&q=" + q, 6000);
            if (body == null) return;
            JSONArray data = new JSONObject(body).optJSONArray("data");
            if (data == null) return;
            for (int i = 0; i < data.length(); i++) {
                JSONObject alb = data.getJSONObject(i);
                SearchCandidate c = new SearchCandidate();
                c.source = "Deezer";
                c.id = String.valueOf(alb.optLong("id", 0));
                c.title = alb.optString("title", "");
                JSONObject art = alb.optJSONObject("artist");
                if (art != null) c.artist = art.optString("name", "");
                c.trackCount = alb.optInt("nb_tracks", 0);
                c.exactTrackMatch = (expectedTracks > 0 && c.trackCount == expectedTracks);
                c.coverUrl = alb.optString("cover_xl", alb.optString("cover_big", ""));
                if (!c.title.isEmpty()) out.add(c);
            }
        } catch (Throwable ignored) {}
    }

    private static String findQuickCoverUrl(String query) {
        try {
            String q = URLEncoder.encode(query.trim(), "UTF-8");
            String body = httpGetUtf8("https://itunes.apple.com/search?term=" + q + "&entity=album&limit=1", 4000);
            if (body != null) {
                JSONArray results = new JSONObject(body).optJSONArray("results");
                if (results != null && results.length() > 0) {
                    String art = results.getJSONObject(0).optString("artworkUrl100", "");
                    if (!art.isEmpty()) return art;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Bitmap downloadThumb(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("User-Agent", "WalkmanCD/2.8");
            if (conn.getResponseCode() == 200) {
                byte[] imgBytes = readAllBytes(conn.getInputStream());
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.length, bounds);
                int sample = 1;
                while ((bounds.outWidth / sample) > 180 || (bounds.outHeight / sample) > 180) {
                    sample *= 2;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                return BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.length, opts);
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    /**
     * Manual search by album/artist keyword: Apple iTunes -> NetEase Cloud Music -> Deezer -> MusicBrainz.
     */
    public static AlbumMetadata searchByKeyword(String keyword, UsbScsiCdDrive.CdToc toc) {
        AlbumMetadata meta = new AlbumMetadata();
        if (toc != null) meta.discId = computeDiscId(toc);
        if (keyword == null || keyword.trim().isEmpty()) return meta;
        String kw = keyword.trim();

        // 1. Apple iTunes
        searchViaItunes(kw, toc, meta);

        // 2. NetEase Cloud Music fallback (especially strong for Chinese / C-Pop / Japanese / Classical)
        if (meta.albumTitle.isEmpty() || meta.coverBitmap == null) {
            searchViaNetease(kw, meta);
        }

        // 3. Deezer fallback (strong for European / Classical / Jazz)
        if (meta.albumTitle.isEmpty() || meta.coverBitmap == null) {
            searchViaDeezer(kw, meta);
        }

        // 4. MusicBrainz release text search fallback (great for classical works)
        if (meta.albumTitle.isEmpty()) {
            searchMusicBrainzRelease("release:\"" + kw.replace("\"", "") + "\"", toc, meta);
        }

        return meta;
    }

    /**
     * Search by CD Catalog Number (e.g. "STEREO400 033-2", "400 033-2", "UCCG-1001", "SK 60760").
     * Strips common spine/cover prefixes (STEREO, DIGITAL, DDD, ADD, AAD, SACD, CD) automatically.
     */
    public static AlbumMetadata searchByCatalogNumber(String rawCatNo, UsbScsiCdDrive.CdToc toc) {
        AlbumMetadata meta = new AlbumMetadata();
        if (toc != null) meta.discId = computeDiscId(toc);
        if (rawCatNo == null || rawCatNo.trim().isEmpty()) return meta;

        String cleaned = cleanCatalogNumber(rawCatNo);
        String compact = cleaned.replaceAll("[\\s\\-]+", "");
        String luceneQuery = "catno:\"" + cleaned + "\" OR catno:\"" + compact + "\"";
        searchMusicBrainzRelease(luceneQuery, toc, meta);
        if (!meta.albumTitle.isEmpty()) {
            meta.sourceLabel = "MusicBrainz (编号 " + cleaned + ")";
        }
        return meta;
    }

    /**
     * Search by CD back-cover Barcode / EAN / UPC (12-14 digits).
     */
    public static AlbumMetadata searchByBarcode(String rawBarcode, UsbScsiCdDrive.CdToc toc) {
        AlbumMetadata meta = new AlbumMetadata();
        if (toc != null) meta.discId = computeDiscId(toc);
        if (rawBarcode == null) return meta;
        String digits = rawBarcode.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return meta;

        searchMusicBrainzRelease("barcode:" + digits, toc, meta);
        if (!meta.albumTitle.isEmpty()) {
            meta.sourceLabel = "MusicBrainz (条码 " + digits + ")";
        }
        return meta;
    }

    private static String cleanCatalogNumber(String raw) {
        String s = raw.trim().toUpperCase(Locale.US);
        // Strip common classical/audiophile prefixes printed before catalog numbers (e.g. "STEREO400 033-2" -> "400 033-2")
        s = s.replaceFirst("^(STEREO|MONO|DIGITAL|DDD|ADD|AAD|SACD|XRCD24|XRCD2|XRCD|HQCD|SHM-CD|UHQCD|CD)\\s*", "");
        return s.replace("\"", "").trim();
    }

    private static void searchMusicBrainzRelease(String luceneQuery, UsbScsiCdDrive.CdToc toc, AlbumMetadata meta) {
        try {
            String encoded = URLEncoder.encode(luceneQuery, "UTF-8");
            String searchUrl = "https://musicbrainz.org/ws/2/release/?query=" + encoded + "&fmt=json&limit=6";
            String searchJson = httpGetMusicBrainz(searchUrl, null, false);
            if (searchJson == null) return;

            JSONArray releases = new JSONObject(searchJson).optJSONArray("releases");
            if (releases == null || releases.length() == 0) return;

            // Pick the release that has a medium matching our CD's exact track count (if TOC is loaded)
            String chosenId = releases.getJSONObject(0).optString("id", "");
            if (toc != null && !toc.tracks.isEmpty()) {
                int expectedTracks = toc.tracks.size();
                outer:
                for (int r = 0; r < releases.length(); r++) {
                    JSONObject rel = releases.getJSONObject(r);
                    JSONArray media = rel.optJSONArray("media");
                    if (media == null) continue;
                    for (int m = 0; m < media.length(); m++) {
                        if (media.getJSONObject(m).optInt("track-count", -1) == expectedTracks) {
                            chosenId = rel.optString("id", "");
                            break outer;
                        }
                    }
                }
            }
            if (chosenId.isEmpty()) return;

            // Respect MusicBrainz 1 req/sec rate limit before fetching full tracklist
            try { Thread.sleep(1300); } catch (InterruptedException ignored) {}

            String detailUrl = "https://musicbrainz.org/ws/2/release/" + chosenId
                    + "?inc=recordings+artists&fmt=json";
            String detailJson = httpGetMusicBrainz(detailUrl, null, false);
            if (detailJson == null) return;

            JSONObject relObj = new JSONObject(detailJson);
            parseSingleRelease(relObj, toc, meta);

            if (!meta.albumTitle.isEmpty()) {
                String query = meta.albumArtist.isEmpty()
                        ? meta.albumTitle : (meta.albumTitle + " " + meta.albumArtist);
                fetchCoverMultiSource(query, meta);
            }
            if (meta.coverBitmap == null && !meta.releaseId.isEmpty()) {
                fetchCoverViaArchive(meta.releaseId, meta);
            }
        } catch (Throwable t) {
            Log.w(TAG, "MusicBrainz release search error: " + t.getMessage());
        }
    }

    private static String httpGetMusicBrainz(String urlStr, SearchProgressListener progress, boolean fastMode) {
        int maxAttempts = fastMode ? 1 : 3;
        int timeoutMs = fastMode ? 4500 : 9000;
        int[] backoffs = new int[]{2500, 4500};
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            // Global rate limiter: guarantee >= 1600ms spacing between any two MusicBrainz requests
            synchronized (MB_RATE_LOCK) {
                long now = System.currentTimeMillis();
                long waitMs = 1600L - (now - lastMbRequestMs);
                if (waitMs > 0) {
                    try { Thread.sleep(waitMs); } catch (InterruptedException ignored) {}
                }
                lastMbRequestMs = System.currentTimeMillis();
            }

            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setRequestProperty("User-Agent", "WalkmanCD/2.14 (walkman-cd@local)");
                conn.setRequestProperty("Accept", "application/json");
                int code = conn.getResponseCode();
                if (code == 200) {
                    return readAllUtf8(conn.getInputStream());
                } else if (code == 503 && attempt + 1 < maxAttempts) {
                    int delay = backoffs[attempt];
                    notifyStep(progress, "MusicBrainz 限流排队中，" + (delay / 1000.0f) + "s 后自动重试...");
                    Thread.sleep(delay);
                } else {
                    Log.w(TAG, "MusicBrainz HTTP " + code + " for " + urlStr);
                    return null;
                }
            } catch (Throwable t) {
                Log.w(TAG, "MusicBrainz HTTP error: " + t.getMessage());
                if (attempt + 1 < maxAttempts) {
                    try { Thread.sleep(1800); } catch (InterruptedException ignored) {}
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    private static void parseSingleRelease(JSONObject rel, UsbScsiCdDrive.CdToc toc, AlbumMetadata meta) throws Exception {
        meta.releaseId = rel.optString("id", "");
        meta.albumTitle = rel.optString("title", "");
        String date = rel.optString("date", "");
        if (date.length() >= 4) meta.year = date.substring(0, 4);

        JSONArray ac = rel.optJSONArray("artist-credit");
        if (ac != null && ac.length() > 0) {
            StringBuilder artSb = new StringBuilder();
            for (int i = 0; i < ac.length(); i++) {
                JSONObject item = ac.getJSONObject(i);
                artSb.append(item.optString("name", ""));
                artSb.append(item.optString("joinphrase", ""));
            }
            meta.albumArtist = artSb.toString().trim();
        }

        JSONArray media = rel.optJSONArray("media");
        if (media == null || media.length() == 0) return;

        meta.discCount = media.length();
        JSONObject bestMedium = media.getJSONObject(0);
        meta.discNumber = bestMedium.optInt("position", 1);

        if (toc != null && !toc.tracks.isEmpty()) {
            int expected = toc.tracks.size();
            for (int m = 0; m < media.length(); m++) {
                JSONObject medium = media.getJSONObject(m);
                JSONArray tracks = medium.optJSONArray("tracks");
                if (tracks != null && tracks.length() == expected) {
                    bestMedium = medium;
                    meta.discNumber = medium.optInt("position", m + 1);
                    break;
                }
            }
        }

        JSONArray tracks = bestMedium.optJSONArray("tracks");
        if (tracks != null) {
            for (int t = 0; t < tracks.length(); t++) {
                JSONObject tr = tracks.getJSONObject(t);
                int num = tr.optInt("position", t + 1);
                String tTitle = tr.optString("title", "");
                if (!tTitle.isEmpty()) {
                    meta.trackTitles.put(num, tTitle);
                }
            }
        }
    }

    private static void fetchCoverMultiSource(String query, AlbumMetadata meta) {
        // 1. Apple iTunes CDN
        fetchCoverViaItunes(query, meta);
        // 2. NetEase Cloud Music (fast in China)
        if (meta.coverBitmap == null) {
            fetchCoverViaNetease(query, meta);
        }
        // 3. Deezer Public API
        if (meta.coverBitmap == null) {
            fetchCoverViaDeezer(query, meta);
        }
    }

    // --- Gnudb (CDDB / FreeDB) ---

    private static void lookupViaGnudb(UsbScsiCdDrive.CdToc toc, AlbumMetadata meta) {
        if (toc == null || toc.tracks.isEmpty()) return;
        try {
            int n = toc.tracks.size();
            int sum = 0;
            StringBuilder offsetsSb = new StringBuilder();
            for (UsbScsiCdDrive.CdTrack tr : toc.tracks) {
                int frame = tr.startLba + 150;
                int sec = frame / 75;
                while (sec > 0) {
                    sum += sec % 10;
                    sec /= 10;
                }
                offsetsSb.append('+').append(frame);
            }
            int firstSec = (toc.tracks.get(0).startLba + 150) / 75;
            int totalSec = (toc.leadOutLba + 150) / 75;
            int discLenSec = Math.max(1, totalSec - firstSec);
            long cddbId = (((long) (sum % 255)) << 24) | ((long) discLenSec << 8) | (n & 0xFF);
            String cddbHex = String.format(Locale.US, "%08x", cddbId);

            String queryUrl = "http://gnudb.gnudb.org/~cddb/cddb.cgi?cmd=cddb+query+"
                    + cddbHex + "+" + n + offsetsSb + "+" + totalSec
                    + "&hello=walkman+local+WalkmanCD+2.4&proto=6";
            String qResp = httpGetUtf8(queryUrl, 7000);
            if (qResp == null) return;

            String category = null;
            String matchedId = null;
            String[] lines = qResp.split("\\r?\\n");
            if (lines.length > 0) {
                String first = lines[0].trim();
                if (first.startsWith("200 ")) {
                    String[] parts = first.split("\\s+");
                    if (parts.length >= 3) {
                        category = parts[1];
                        matchedId = parts[2];
                    }
                } else if ((first.startsWith("210") || first.startsWith("211")) && lines.length > 1) {
                    String[] parts = lines[1].trim().split("\\s+");
                    if (parts.length >= 2) {
                        category = parts[0];
                        matchedId = parts[1];
                    }
                }
            }
            if (category == null || matchedId == null) return;

            String readUrl = "http://gnudb.gnudb.org/~cddb/cddb.cgi?cmd=cddb+read+"
                    + category + "+" + matchedId
                    + "&hello=walkman+local+WalkmanCD+2.4&proto=6";
            String rResp = httpGetUtf8(readUrl, 7000);
            if (rResp == null) return;

            for (String line : rResp.split("\\r?\\n")) {
                if (line.startsWith("DTITLE=")) {
                    String dt = line.substring(7).trim();
                    int sep = dt.indexOf(" / ");
                    if (sep > 0) {
                        meta.albumArtist = dt.substring(0, sep).trim();
                        meta.albumTitle = dt.substring(sep + 3).trim();
                    } else {
                        meta.albumTitle = dt;
                    }
                } else if (line.startsWith("DYEAR=")) {
                    String yr = line.substring(6).trim();
                    if (yr.length() >= 4) meta.year = yr.substring(0, 4);
                } else if (line.startsWith("TTITLE")) {
                    int eq = line.indexOf('=');
                    if (eq > 6) {
                        try {
                            int idx = Integer.parseInt(line.substring(6, eq)) + 1;
                            String tVal = line.substring(eq + 1).trim();
                            String prev = meta.trackTitles.get(idx);
                            meta.trackTitles.put(idx, prev == null ? tVal : (prev + tVal));
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
            if (!meta.albumTitle.isEmpty()) {
                meta.sourceLabel = "Gnudb (CDDB)";
            }
        } catch (Throwable t) {
            Log.w(TAG, "Gnudb lookup note: " + t.getMessage());
        }
    }

    // --- MusicBrainz ---

    private static void parseMusicBrainzJson(String jsonStr, UsbScsiCdDrive.CdToc toc, AlbumMetadata meta) throws Exception {
        JSONObject root = new JSONObject(jsonStr);
        JSONArray releases = root.optJSONArray("releases");
        if (releases == null || releases.length() == 0) return;

        JSONObject bestRel = releases.getJSONObject(0);
        JSONObject bestMedium = null;
        int bestDiscPos = 1;
        int bestDiscCount = 1;

        for (int r = 0; r < releases.length(); r++) {
            JSONObject rel = releases.getJSONObject(r);
            JSONArray media = rel.optJSONArray("media");
            if (media == null) continue;
            for (int m = 0; m < media.length(); m++) {
                JSONObject medium = media.getJSONObject(m);
                JSONArray discs = medium.optJSONArray("discs");
                if (discs != null) {
                    for (int d = 0; d < discs.length(); d++) {
                        if (meta.discId.equals(discs.getJSONObject(d).optString("id", ""))) {
                            bestRel = rel;
                            bestMedium = medium;
                            bestDiscPos = medium.optInt("position", m + 1);
                            bestDiscCount = media.length();
                            break;
                        }
                    }
                }
                if (bestMedium != null) break;
            }
            if (bestMedium != null) break;
        }

        if (bestMedium == null) {
            JSONArray media = bestRel.optJSONArray("media");
            if (media != null) {
                bestDiscCount = media.length();
                for (int m = 0; m < media.length(); m++) {
                    JSONObject medium = media.getJSONObject(m);
                    JSONArray tracks = medium.optJSONArray("tracks");
                    if (tracks != null && tracks.length() == toc.tracks.size()) {
                        bestMedium = medium;
                        bestDiscPos = medium.optInt("position", m + 1);
                        break;
                    }
                }
            }
        }

        meta.releaseId = bestRel.optString("id", "");
        meta.albumTitle = bestRel.optString("title", "");
        meta.discNumber = bestDiscPos;
        meta.discCount = bestDiscCount;

        String date = bestRel.optString("date", "");
        if (date.length() >= 4) meta.year = date.substring(0, 4);

        JSONArray ac = bestRel.optJSONArray("artist-credit");
        if (ac != null && ac.length() > 0) {
            StringBuilder artSb = new StringBuilder();
            for (int i = 0; i < ac.length(); i++) {
                JSONObject item = ac.getJSONObject(i);
                artSb.append(item.optString("name", ""));
                artSb.append(item.optString("joinphrase", ""));
            }
            meta.albumArtist = artSb.toString().trim();
        }

        if (bestMedium != null) {
            JSONArray tracks = bestMedium.optJSONArray("tracks");
            if (tracks != null) {
                for (int t = 0; t < tracks.length(); t++) {
                    JSONObject tr = tracks.getJSONObject(t);
                    int num = tr.optInt("position", t + 1);
                    String tTitle = tr.optString("title", "");
                    if (!tTitle.isEmpty()) {
                        meta.trackTitles.put(num, tTitle);
                    }
                }
            }
        }
    }

    // --- Apple iTunes ---

    private static void searchViaItunes(String keyword, UsbScsiCdDrive.CdToc toc, AlbumMetadata meta) {
        try {
            String q = URLEncoder.encode(keyword, "UTF-8");
            String body = httpGetUtf8("https://itunes.apple.com/search?term=" + q + "&entity=album&limit=3", 6000);
            if (body == null) return;
            JSONArray results = new JSONObject(body).optJSONArray("results");
            if (results != null && results.length() > 0) {
                JSONObject alb = results.getJSONObject(0);
                meta.albumTitle = alb.optString("collectionName", "");
                meta.albumArtist = alb.optString("artistName", "");
                String relDate = alb.optString("releaseDate", "");
                if (relDate.length() >= 4) meta.year = relDate.substring(0, 4);
                long collectionId = alb.optLong("collectionId", 0);
                String art100 = alb.optString("artworkUrl100", "");
                if (!art100.isEmpty()) {
                    downloadImage(art100.replace("100x100bb", "1000x1000bb"), meta);
                }
                if (collectionId > 0) {
                    fetchItunesTracks(collectionId, toc, meta);
                }
                meta.sourceLabel = "Apple iTunes";
            }
        } catch (Throwable t) {
            Log.w(TAG, "iTunes search note: " + t.getMessage());
        }
    }

    private static void fetchCoverViaItunes(String query, AlbumMetadata meta) {
        try {
            String q = URLEncoder.encode(query.trim(), "UTF-8");
            String body = httpGetUtf8("https://itunes.apple.com/search?term=" + q + "&entity=album&limit=3", 6000);
            if (body == null) return;
            JSONArray results = new JSONObject(body).optJSONArray("results");
            if (results != null && results.length() > 0) {
                String art100 = results.getJSONObject(0).optString("artworkUrl100", "");
                if (!art100.isEmpty()) {
                    downloadImage(art100.replace("100x100bb", "1000x1000bb"), meta);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "iTunes cover note: " + t.getMessage());
        }
    }

    private static void fetchItunesTracks(long collectionId, UsbScsiCdDrive.CdToc toc, AlbumMetadata meta) {
        try {
            String body = httpGetUtf8("https://itunes.apple.com/lookup?id=" + collectionId + "&entity=song", 6000);
            if (body == null) return;
            JSONArray results = new JSONObject(body).optJSONArray("results");
            if (results == null) return;

            Map<Integer, Map<Integer, String>> byDisc = new HashMap<>();
            int maxDisc = 1;
            for (int i = 0; i < results.length(); i++) {
                JSONObject item = results.getJSONObject(i);
                if ("track".equals(item.optString("wrapperType"))) {
                    int disc = item.optInt("discNumber", 1);
                    int num = item.optInt("trackNumber", 0);
                    String name = item.optString("trackName", "");
                    if (disc > maxDisc) maxDisc = disc;
                    if (num > 0 && !name.isEmpty()) {
                        Map<Integer, String> discMap = byDisc.get(disc);
                        if (discMap == null) {
                            discMap = new HashMap<>();
                            byDisc.put(disc, discMap);
                        }
                        discMap.put(num, name);
                    }
                }
            }

            int targetDisc = 1;
            if (toc != null && byDisc.size() > 1) {
                int expectedCount = toc.tracks.size();
                for (Map.Entry<Integer, Map<Integer, String>> entry : byDisc.entrySet()) {
                    if (entry.getValue().size() == expectedCount) {
                        targetDisc = entry.getKey();
                        break;
                    }
                }
            }
            meta.discNumber = targetDisc;
            meta.discCount = maxDisc;
            Map<Integer, String> chosen = byDisc.get(targetDisc);
            if (chosen != null) {
                meta.trackTitles.putAll(chosen);
            }
        } catch (Throwable ignored) {
        }
    }

    // --- NetEase Cloud Music (网易云音乐) ---

    private static void searchViaNetease(String keyword, AlbumMetadata meta) {
        try {
            String q = URLEncoder.encode(keyword, "UTF-8");
            String body = httpGetUtf8("https://music.163.com/api/search/get/web?type=10&limit=3&s=" + q, 6000);
            if (body == null) return;
            JSONObject result = new JSONObject(body).optJSONObject("result");
            if (result == null) return;
            JSONArray albums = result.optJSONArray("albums");
            if (albums != null && albums.length() > 0) {
                JSONObject alb = albums.getJSONObject(0);
                if (meta.albumTitle.isEmpty()) {
                    meta.albumTitle = alb.optString("name", "");
                    JSONObject artist = alb.optJSONObject("artist");
                    if (artist != null) meta.albumArtist = artist.optString("name", "");
                    meta.sourceLabel = "网易云音乐";
                }
                if (meta.coverBitmap == null) {
                    String picUrl = alb.optString("picUrl", "");
                    if (!picUrl.isEmpty()) {
                        downloadImage(picUrl + "?param=800y800", meta);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "NetEase search note: " + t.getMessage());
        }
    }

    private static void fetchCoverViaNetease(String query, AlbumMetadata meta) {
        try {
            String q = URLEncoder.encode(query.trim(), "UTF-8");
            String body = httpGetUtf8("https://music.163.com/api/search/get/web?type=10&limit=3&s=" + q, 6000);
            if (body == null) return;
            JSONObject result = new JSONObject(body).optJSONObject("result");
            if (result == null) return;
            JSONArray albums = result.optJSONArray("albums");
            if (albums != null && albums.length() > 0) {
                String picUrl = albums.getJSONObject(0).optString("picUrl", "");
                if (!picUrl.isEmpty()) {
                    downloadImage(picUrl + "?param=800y800", meta);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "NetEase cover note: " + t.getMessage());
        }
    }

    // --- Deezer Public API ---

    private static void searchViaDeezer(String keyword, AlbumMetadata meta) {
        try {
            String q = URLEncoder.encode(keyword, "UTF-8");
            String body = httpGetUtf8("https://api.deezer.com/search/album?limit=3&q=" + q, 6000);
            if (body == null) return;
            JSONArray data = new JSONObject(body).optJSONArray("data");
            if (data != null && data.length() > 0) {
                JSONObject alb = data.getJSONObject(0);
                if (meta.albumTitle.isEmpty()) {
                    meta.albumTitle = alb.optString("title", "");
                    JSONObject art = alb.optJSONObject("artist");
                    if (art != null) meta.albumArtist = art.optString("name", "");
                    meta.sourceLabel = "Deezer";
                }
                if (meta.coverBitmap == null) {
                    String cover = alb.optString("cover_xl", alb.optString("cover_big", ""));
                    if (!cover.isEmpty()) downloadImage(cover, meta);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Deezer search note: " + t.getMessage());
        }
    }

    private static void fetchCoverViaDeezer(String query, AlbumMetadata meta) {
        try {
            String q = URLEncoder.encode(query.trim(), "UTF-8");
            String body = httpGetUtf8("https://api.deezer.com/search/album?limit=3&q=" + q, 6000);
            if (body == null) return;
            JSONArray data = new JSONObject(body).optJSONArray("data");
            if (data != null && data.length() > 0) {
                JSONObject alb = data.getJSONObject(0);
                String cover = alb.optString("cover_xl", alb.optString("cover_big", ""));
                if (!cover.isEmpty()) downloadImage(cover, meta);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Deezer cover note: " + t.getMessage());
        }
    }

    // --- Cover Art Archive & Helpers ---

    private static void fetchCoverViaArchive(String releaseId, AlbumMetadata meta) {
        downloadImage("https://coverartarchive.org/release/" + releaseId + "/front-500", meta);
    }

    private static void downloadImage(String urlStr, AlbumMetadata meta) {
        downloadImageWithHeaders(urlStr, meta, false);
    }

    private static void downloadImageWithHeaders(String urlStr, AlbumMetadata meta, boolean useDiscogsAuth) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", "WalkmanCD/2.12");
            if (useDiscogsAuth && hasDiscogsToken()) {
                conn.setRequestProperty("Authorization", "Discogs token=" + discogsToken);
            }
            if (conn.getResponseCode() == 200) {
                byte[] imgBytes = readAllBytes(conn.getInputStream());
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.length, bounds);
                int sample = 1;
                while ((bounds.outWidth / sample) > 800 || (bounds.outHeight / sample) > 800) {
                    sample *= 2;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                Bitmap bmp = BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.length, opts);
                if (bmp != null) {
                    // Always re-encode as standard Baseline JPEG (<= 800px) for 100% Sony Walkman compatibility
                    ByteArrayOutputStream jpegOut = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 90, jpegOut);
                    meta.coverJpegBytes = jpegOut.toByteArray();
                    meta.coverBitmap = bmp;
                    meta.coverWidth = bmp.getWidth();
                    meta.coverHeight = bmp.getHeight();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Image download note: " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String httpGetUtf8(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "WalkmanCD/2.4 (Android)");
            conn.setRequestProperty("Referer", "https://music.163.com/");
            if (conn.getResponseCode() == 200) {
                return readAllUtf8(conn.getInputStream());
            }
        } catch (Throwable t) {
            Log.w(TAG, "HTTP note (" + urlStr + "): " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static AlbumMetadata loadFromCache(Context ctx, String discId) {
        try {
            File dir = new File(ctx.getFilesDir(), "cd_meta_cache");
            String safeId = discId.replaceAll("[^A-Za-z0-9._-]", "_");
            File jsonFile = new File(dir, safeId + ".json");
            if (!jsonFile.exists()) return null;

            String jsonStr;
            try (FileInputStream fis = new FileInputStream(jsonFile)) {
                jsonStr = readAllUtf8(fis);
            }
            JSONObject obj = new JSONObject(jsonStr);
            AlbumMetadata meta = new AlbumMetadata();
            meta.discId = discId;
            meta.albumTitle = obj.optString("albumTitle", "");
            meta.albumArtist = obj.optString("albumArtist", "");
            meta.year = obj.optString("year", "");
            meta.releaseId = obj.optString("releaseId", "");
            meta.sourceLabel = obj.optString("sourceLabel", "本地缓存");
            meta.discNumber = obj.optInt("discNumber", 1);
            meta.discCount = obj.optInt("discCount", 1);

            JSONObject tracksObj = obj.optJSONObject("tracks");
            if (tracksObj != null) {
                JSONArray names = tracksObj.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        String k = names.getString(i);
                        meta.trackTitles.put(Integer.parseInt(k), tracksObj.getString(k));
                    }
                }
            }

            File jpgFile = new File(dir, safeId + ".jpg");
            if (jpgFile.exists()) {
                byte[] imgBytes;
                try (FileInputStream fis = new FileInputStream(jpgFile)) {
                    imgBytes = readAllBytes(fis);
                }
                Bitmap bmp = BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.length);
                if (bmp != null) {
                    meta.coverJpegBytes = imgBytes;
                    meta.coverBitmap = bmp;
                    meta.coverWidth = bmp.getWidth();
                    meta.coverHeight = bmp.getHeight();
                }
            }
            return meta;
        } catch (Throwable t) {
            Log.w(TAG, "Cache load note: " + t.getMessage());
            return null;
        }
    }

    private static void saveToCache(Context ctx, AlbumMetadata meta) {
        try {
            File dir = new File(ctx.getFilesDir(), "cd_meta_cache");
            if (!dir.exists() && !dir.mkdirs()) return;
            String safeId = meta.discId.replaceAll("[^A-Za-z0-9._-]", "_");

            JSONObject obj = new JSONObject();
            obj.put("albumTitle", meta.albumTitle);
            obj.put("albumArtist", meta.albumArtist);
            obj.put("year", meta.year);
            obj.put("releaseId", meta.releaseId);
            obj.put("sourceLabel", meta.sourceLabel);
            obj.put("discNumber", meta.discNumber);
            obj.put("discCount", meta.discCount);

            JSONObject tracksObj = new JSONObject();
            for (Map.Entry<Integer, String> e : meta.trackTitles.entrySet()) {
                tracksObj.put(String.valueOf(e.getKey()), e.getValue());
            }
            obj.put("tracks", tracksObj);

            File jsonFile = new File(dir, safeId + ".json");
            try (FileOutputStream fos = new FileOutputStream(jsonFile)) {
                fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            }

            if (meta.coverJpegBytes != null && meta.coverJpegBytes.length > 0) {
                File jpgFile = new File(dir, safeId + ".jpg");
                try (FileOutputStream fos = new FileOutputStream(jpgFile)) {
                    fos.write(meta.coverJpegBytes);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Cache save note: " + t.getMessage());
        }
    }

    private static byte[] readAllBytes(InputStream in) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toByteArray();
    }

    private static String readAllUtf8(InputStream in) throws Exception {
        return new String(readAllBytes(in), StandardCharsets.UTF_8);
    }
}
