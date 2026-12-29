package com.walkman.tagger;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Multi-Source Parallel Full-Volume HD Cover Art Search Engine:
 *   QQ 音乐 + 网易云音乐 (cloudsearch) + Apple iTunes (CN + HK/Global) + Deezer + Discogs
 * - 3-field search: Track/Work + Album + Artist/Performer/Conductor/Orchestra
 * - Runs all sources in parallel for fast full-volume recall (20-25 per source)
 * - Auto-broadens when strict multi-field query yields too few results
 * - Ranks ALL results across ALL sources strictly by text similarity score
 * - Supports local visual similarity comparison (16x16 RGB correlation) against existing cover
 * - Preserves full native resolution up to 1000x1000 as Baseline JPEG
 */
public class CoverSearchEngine {

    private static volatile String discogsToken = "";

    public static void setDiscogsToken(String tok) {
        discogsToken = (tok != null) ? tok.trim() : "";
    }

    public static boolean hasDiscogsToken() {
        return discogsToken != null && !discogsToken.isEmpty();
    }

    public static class CoverCandidate {
        public String source = "";
        public String albumId = "";
        public String title = "";
        public String album = "";
        public String artist = "";
        public String year = "";
        public String trackNumber = "";
        public long durationMs = 0;
        public boolean durationMatched = false;
        public String thumbUrl = "";
        public String hdUrl = "";
        public int hdWidth = 0;
        public int hdHeight = 0;
        public int score = 0;
        public int visualSim = -1; // 0..100 when compared to existing cover
        public Bitmap thumbBitmap;
        public DownloadedCover cachedDownload;
    }

    public static class DownloadedCover {
        public byte[] baselineJpeg;
        public int origWidth;
        public int origHeight;
        public int outWidth;
        public int outHeight;
        public Bitmap previewBitmap;
    }

    public static int getSourcePriority(String source) {
        if ("Apple iTunes".equals(source)) return 5;
        if ("QQ 音乐".equals(source)) return 4;
        if ("Discogs".equals(source)) return 3;
        if ("Deezer".equals(source)) return 2;
        if ("网易云音乐".equals(source)) return 1;
        return 0;
    }

    /**
     * Fast thumbnail-only download (5-15KB) for rapid visual similarity screening in batch mode.
     */
    public static Bitmap fetchQuickThumb(CoverCandidate c) {
        if (c == null) return null;
        if (c.thumbBitmap != null && !c.thumbBitmap.isRecycled()) return c.thumbBitmap;
        String url = (c.thumbUrl != null && !c.thumbUrl.isEmpty()) ? c.thumbUrl : c.hdUrl;
        if (url == null || url.isEmpty()) return null;
        String ref = url.contains("gtimg.cn") ? "https://y.qq.com/" : "https://music.163.com/";
        byte[] raw = httpGetBytes(url, "Discogs".equals(c.source), ref);
        if (raw == null) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = 1;
        return BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
    }

    public static String normalizeFuzzy(String raw) {
        if (raw == null) return "";
        return raw.replace('\u3000', ' ')
                .replaceAll("[《》「」【】()（）\\[\\]·•,:;：；\"'“”_\\-]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 0x4E00 && ch <= 0x9FFF) return true;
        }
        return false;
    }

    public static List<CoverCandidate> search(String trackOrWork, String albumQuery,
                                              String performerOrArtist, boolean singleTrackMode) {
        return search(trackOrWork, albumQuery, performerOrArtist, singleTrackMode, 0);
    }

    public static List<CoverCandidate> search(String trackOrWork, String albumQuery,
                                              String performerOrArtist, boolean singleTrackMode,
                                              long localDurationMs) {
        String t = normalizeFuzzy(trackOrWork);
        String alb = normalizeFuzzy(albumQuery);
        String art = normalizeFuzzy(performerOrArtist);

        String fullQuery = joinNonEmpty(t, alb, art);
        if (fullQuery.isEmpty()) return new ArrayList<>();

        List<CoverCandidate> raw = Collections.synchronizedList(new ArrayList<>());
        boolean isCjk = containsCjk(fullQuery);

        // Pass 1: Parallel full-volume search across ALL 5 sources
        // Also search swapped order (Artist <-> Track/Album) automatically so both "曲名-歌手" and "歌手-曲名" work seamlessly!
        queryAllSourcesParallel(fullQuery, singleTrackMode, isCjk, raw);

        String swappedQuery = "";
        if (!art.isEmpty() && !t.isEmpty()) {
            swappedQuery = joinNonEmpty(art, t, alb);
        } else if (!art.isEmpty() && !alb.isEmpty()) {
            swappedQuery = joinNonEmpty(art, alb);
        }
        if (!swappedQuery.isEmpty() && !swappedQuery.equalsIgnoreCase(fullQuery)) {
            queryAllSourcesParallel(swappedQuery, singleTrackMode, isCjk, raw);
        }

        // Pass 2: Auto-broaden if combined multi-field query was too strict (including art alone in case filename was 曲名-歌手)
        if (raw.size() < 12) {
            List<String> fallbacks = new ArrayList<>();
            if (!t.isEmpty() && !art.isEmpty()) {
                if (!(t + " " + art).equalsIgnoreCase(fullQuery)) fallbacks.add(t + " " + art);
                if (!(art + " " + t).equalsIgnoreCase(fullQuery) && !(art + " " + t).equalsIgnoreCase(swappedQuery)) {
                    fallbacks.add(art + " " + t);
                }
            }
            if (!alb.isEmpty() && !art.isEmpty()) {
                if (!(alb + " " + art).equalsIgnoreCase(fullQuery)) fallbacks.add(alb + " " + art);
                if (!(art + " " + alb).equalsIgnoreCase(fullQuery) && !(art + " " + alb).equalsIgnoreCase(swappedQuery)) {
                    fallbacks.add(art + " " + alb);
                }
            }
            if (!t.isEmpty() && !t.equalsIgnoreCase(fullQuery)) fallbacks.add(t);
            if (!alb.isEmpty() && !alb.equalsIgnoreCase(fullQuery) && !alb.equalsIgnoreCase(t)) fallbacks.add(alb);
            if (!art.isEmpty() && !art.equalsIgnoreCase(fullQuery) && !art.equalsIgnoreCase(t) && !art.equalsIgnoreCase(alb)) {
                fallbacks.add(art);
            }
            for (String fb : fallbacks) {
                queryAllSourcesParallel(fb, singleTrackMode, containsCjk(fb), raw);
                if (raw.size() >= 25) break;
            }
        }

        // Deduplicate by hdUrl (keeping highest-info entry)
        List<CoverCandidate> dedup = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        synchronized (raw) {
            for (CoverCandidate c : raw) {
                if (c.hdUrl != null && !c.hdUrl.isEmpty() && seen.add(c.hdUrl)) {
                    int sNormal = computeSimilarityScore(c, t, alb, art);
                    int sSwappedTrack = (!t.isEmpty() && !art.isEmpty())
                            ? computeSimilarityScore(c, art, alb, t) : 0;
                    int sSwappedAlbum = (!alb.isEmpty() && !art.isEmpty())
                            ? computeSimilarityScore(c, t, art, alb) : 0;
                    c.score = Math.max(sNormal, Math.max(sSwappedTrack, sSwappedAlbum));
                    if (localDurationMs > 0 && c.durationMs > 0) {
                        long diff = Math.abs(c.durationMs - localDurationMs);
                        if (diff <= 3000) {
                            c.score += 85;
                            c.durationMatched = true;
                        } else if (diff <= 8000) {
                            c.score += 40;
                            c.durationMatched = true;
                        }
                    }
                    dedup.add(c);
                }
            }
        }

        // Sort by similarity score descending, breaking ties by source priority (Apple iTunes > QQ > Discogs > Deezer > NetEase)
        Collections.sort(dedup, (a, b) -> {
            int cmp = Integer.compare(b.score, a.score);
            if (cmp != 0) return cmp;
            return Integer.compare(getSourcePriority(b.source), getSourcePriority(a.source));
        });
        return dedup;
    }

    private static int computeSimilarityScore(CoverCandidate c, String qTrack, String qAlbum, String qArtist) {
        String cTitle = normalizeFuzzy(c.title).toLowerCase(Locale.US);
        String cAlbum = normalizeFuzzy(c.album.isEmpty() ? c.title : c.album).toLowerCase(Locale.US);
        String cArtist = normalizeFuzzy(c.artist).toLowerCase(Locale.US);
        String cAll = (cTitle + " " + cAlbum + " " + cArtist).trim();

        int score = 0;

        if (!qTrack.isEmpty()) {
            String qt = qTrack.toLowerCase(Locale.US);
            if (cTitle.equals(qt) || cAlbum.equals(qt)) score += 120;
            else if (cTitle.contains(qt) || cAlbum.contains(qt)) score += 75;
            else if (qt.contains(cTitle) && cTitle.length() >= 2) score += 55;
            score += tokenOverlapScore(qt, cAll, 50);
        }

        if (!qAlbum.isEmpty()) {
            String qa = qAlbum.toLowerCase(Locale.US);
            if (cAlbum.equals(qa) || cTitle.equals(qa)) score += 120;
            else if (cAlbum.contains(qa) || cTitle.contains(qa)) score += 75;
            else if (qa.contains(cAlbum) && cAlbum.length() >= 2) score += 55;
            score += tokenOverlapScore(qa, cAll, 50);
        }

        if (!qArtist.isEmpty()) {
            String qr = qArtist.toLowerCase(Locale.US);
            if (cArtist.equals(qr)) score += 90;
            else if (cArtist.contains(qr) || cAll.contains(qr)) score += 60;
            score += tokenOverlapScore(qr, cAll, 45);
        }

        // Mild source preference bonus (Apple iTunes > QQ 音乐 > Discogs > Deezer > 网易云音乐)
        score += getSourcePriority(c.source) * 3;
        return score;
    }

    private static int tokenOverlapScore(String query, String target, int maxPoints) {
        String[] tokens = query.split("\\s+");
        if (tokens.length == 0) return 0;
        int matched = 0;
        int valid = 0;
        for (String tok : tokens) {
            if (tok.isEmpty()) continue;
            valid++;
            if (target.contains(tok)) {
                matched++;
            } else if (containsCjk(tok) && tok.length() >= 2) {
                int cjkHit = 0;
                for (int i = 0; i < tok.length(); i++) {
                    if (target.indexOf(tok.charAt(i)) >= 0) cjkHit++;
                }
                if (cjkHit * 2 >= tok.length()) matched++;
            }
        }
        return valid == 0 ? 0 : (matched * maxPoints) / valid;
    }

    private static void queryAllSourcesParallel(String kw, boolean singleTrackMode, boolean isCjk,
                                                List<CoverCandidate> out) {
        List<Runnable> tasks = new ArrayList<>();
        // 1. QQ Music (huge coverage for Chinese pop, Mandopop, Cantopop & classical!)
        tasks.add(() -> queryQqMusic(kw, out));
        // 2. NetEase Cloud Music (cloudsearch/pc — both songs & albums!)
        tasks.add(() -> queryNetEase(kw, 1, out));
        tasks.add(() -> queryNetEase(kw, 10, out));
        // 3. Apple iTunes (for CJK, query BOTH HK and CN; for non-CJK, query Global)
        if (isCjk) {
            tasks.add(() -> queryItunes(kw, singleTrackMode ? "song" : "album", "hk", out));
            tasks.add(() -> queryItunes(kw, singleTrackMode ? "album" : "song", "hk", out));
            tasks.add(() -> queryItunes(kw, singleTrackMode ? "song" : "album", "cn", out));
        } else {
            tasks.add(() -> queryItunes(kw, "album", "", out));
            tasks.add(() -> queryItunes(kw, "song", "", out));
        }
        // 4. Deezer
        tasks.add(() -> queryDeezer(kw, singleTrackMode, out));
        // 5. Discogs (if token set)
        if (hasDiscogsToken()) {
            tasks.add(() -> queryDiscogs(kw, out));
        }

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(6, tasks.size()));
        CountDownLatch latch = new CountDownLatch(tasks.size());
        for (Runnable r : tasks) {
            pool.execute(() -> {
                try {
                    r.run();
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            latch.await(9, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        } finally {
            pool.shutdownNow();
        }
    }

    private static void queryQqMusic(String kw, List<CoverCandidate> out) {
        try {
            String q = URLEncoder.encode(kw, "UTF-8");
            String body = httpGet("https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=" + q + "&p=1&n=25&format=json",
                    false, "https://y.qq.com/");
            if (body == null) return;
            JSONObject data = new JSONObject(body).optJSONObject("data");
            if (data == null) return;
            JSONObject songObj = data.optJSONObject("song");
            if (songObj == null) return;
            JSONArray list = songObj.optJSONArray("list");
            if (list == null) return;

            Set<String> seenMids = new HashSet<>();
            for (int i = 0; i < list.length(); i++) {
                JSONObject it = list.getJSONObject(i);
                String mid = it.optString("albummid", "").trim();
                if (mid.isEmpty() || !seenMids.add(mid)) continue;

                CoverCandidate c = new CoverCandidate();
                c.source = "QQ 音乐";
                c.albumId = mid;
                c.title = it.optString("songname", "");
                c.album = it.optString("albumname", c.title);
                if (c.title.isEmpty()) c.title = c.album;
                int intervalSec = it.optInt("interval", 0);
                if (intervalSec > 0) c.durationMs = intervalSec * 1000L;
                int cdIdx = it.optInt("belongCD", 0);
                if (cdIdx > 0) c.trackNumber = String.valueOf(cdIdx);
                JSONArray singers = it.optJSONArray("singer");
                if (singers != null && singers.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int s = 0; s < Math.min(2, singers.length()); s++) {
                        String sn = singers.getJSONObject(s).optString("name", "");
                        if (!sn.isEmpty()) {
                            if (sb.length() > 0) sb.append(" / ");
                            sb.append(sn);
                        }
                    }
                    c.artist = sb.toString();
                }
                c.thumbUrl = "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + mid + ".jpg";
                c.hdUrl = "https://y.gtimg.cn/music/photo_new/T002R800x800M000" + mid + ".jpg";
                out.add(c);
            }
        } catch (Throwable ignored) {}
    }

    private static void queryNetEase(String kw, int type, List<CoverCandidate> out) {
        try {
            String form = "s=" + URLEncoder.encode(kw, "UTF-8") + "&type=" + type + "&limit=25&offset=0";
            String body = httpPostForm("https://music.163.com/api/cloudsearch/pc", form, "https://music.163.com/");
            if (body == null) return;
            JSONObject r = new JSONObject(body).optJSONObject("result");
            if (r == null) return;

            if (type == 1) {
                JSONArray songs = r.optJSONArray("songs");
                if (songs == null) return;
                for (int i = 0; i < songs.length(); i++) {
                    JSONObject s = songs.getJSONObject(i);
                    JSONObject al = s.optJSONObject("al");
                    if (al == null) al = s.optJSONObject("album");
                    String pic = (al != null) ? al.optString("picUrl", "") : "";
                    if (pic.isEmpty()) continue;
                    if (pic.startsWith("http://")) pic = "https://" + pic.substring(7);
                    CoverCandidate c = new CoverCandidate();
                    c.source = "网易云音乐";
                    c.albumId = (al != null) ? al.optString("id", "") : "";
                    c.title = s.optString("name", "");
                    c.album = (al != null) ? al.optString("name", c.title) : c.title;
                    long dt = s.optLong("dt", 0);
                    if (dt > 0) c.durationMs = dt;
                    int no = s.optInt("no", 0);
                    if (no > 0) c.trackNumber = String.valueOf(no);
                    JSONArray arts = s.optJSONArray("ar");
                    if (arts == null) arts = s.optJSONArray("artists");
                    if (arts != null && arts.length() > 0) {
                        c.artist = arts.getJSONObject(0).optString("name", "");
                    }
                    c.thumbUrl = pic + "?param=240y240";
                    c.hdUrl = pic + "?param=1000y1000";
                    out.add(c);
                }
            } else {
                JSONArray albs = r.optJSONArray("albums");
                if (albs == null) return;
                for (int i = 0; i < albs.length(); i++) {
                    JSONObject it = albs.getJSONObject(i);
                    String pic = it.optString("picUrl", "");
                    if (pic.isEmpty()) continue;
                    if (pic.startsWith("http://")) pic = "https://" + pic.substring(7);
                    CoverCandidate c = new CoverCandidate();
                    c.source = "网易云音乐";
                    c.albumId = it.optString("id", "");
                    c.title = it.optString("name", "");
                    c.album = c.title;
                    JSONObject artObj = it.optJSONObject("artist");
                    if (artObj != null) c.artist = artObj.optString("name", "");
                    c.thumbUrl = pic + "?param=240y240";
                    c.hdUrl = pic + "?param=1000y1000";
                    out.add(c);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void queryItunes(String kw, String entity, String country, List<CoverCandidate> out) {
        try {
            String q = URLEncoder.encode(kw, "UTF-8");
            String cParam = (country != null && !country.isEmpty()) ? ("&country=" + country) : "";
            String body = httpGet("https://itunes.apple.com/search?term=" + q + "&entity=" + entity + "&limit=25" + cParam,
                    false, null);
            if (body == null) return;
            JSONArray res = new JSONObject(body).optJSONArray("results");
            if (res == null) return;
            for (int i = 0; i < res.length(); i++) {
                JSONObject it = res.getJSONObject(i);
                String art100 = it.optString("artworkUrl100", "");
                if (art100.isEmpty()) continue;
                CoverCandidate c = new CoverCandidate();
                c.source = "Apple iTunes";
                c.albumId = it.optString("collectionId", "");
                c.album = it.optString("collectionName", "");
                c.title = "song".equals(entity) ? it.optString("trackName", c.album) : c.album;
                c.artist = it.optString("artistName", "");
                String d = it.optString("releaseDate", "");
                if (d.length() >= 4) c.year = d.substring(0, 4);
                long dur = it.optLong("trackTimeMillis", 0);
                if (dur > 0) c.durationMs = dur;
                int tn = it.optInt("trackNumber", 0);
                if (tn > 0) c.trackNumber = String.valueOf(tn);
                c.thumbUrl = art100;
                c.hdUrl = art100.replace("100x100bb", "1000x1000bb");
                out.add(c);
            }
        } catch (Throwable ignored) {}
    }

    private static void queryDeezer(String kw, boolean singleTrackMode, List<CoverCandidate> out) {
        try {
            String q = URLEncoder.encode(kw, "UTF-8");
            String ep = singleTrackMode
                    ? "https://api.deezer.com/search?limit=20&q="
                    : "https://api.deezer.com/search/album?limit=20&q=";
            String body = httpGet(ep + q, false, null);
            if (body == null) return;
            JSONArray data = new JSONObject(body).optJSONArray("data");
            if (data == null) return;
            for (int i = 0; i < data.length(); i++) {
                JSONObject it = data.getJSONObject(i);
                JSONObject albObj = singleTrackMode ? it.optJSONObject("album") : it;
                if (albObj == null) continue;
                String cov = albObj.optString("cover_xl", albObj.optString("cover_big", ""));
                if (cov.isEmpty()) continue;
                CoverCandidate c = new CoverCandidate();
                c.source = "Deezer";
                c.albumId = albObj.optString("id", "");
                c.title = it.optString("title", "");
                c.album = albObj.optString("title", c.title);
                int durSec = it.optInt("duration", 0);
                if (durSec > 0) c.durationMs = durSec * 1000L;
                JSONObject artObj = it.optJSONObject("artist");
                if (artObj != null) c.artist = artObj.optString("name", "");
                c.thumbUrl = albObj.optString("cover_medium", cov);
                c.hdUrl = cov;
                out.add(c);
            }
        } catch (Throwable ignored) {}
    }

    private static void queryDiscogs(String kw, List<CoverCandidate> out) {
        try {
            String q = URLEncoder.encode(kw, "UTF-8");
            String body = httpGet("https://api.discogs.com/database/search?q=" + q + "&type=release&format=CD&per_page=20",
                    true, null);
            if (body == null) return;
            JSONArray res = new JSONObject(body).optJSONArray("results");
            if (res == null) return;
            for (int i = 0; i < res.length(); i++) {
                JSONObject it = res.getJSONObject(i);
                String cov = it.optString("cover_image", it.optString("thumb", ""));
                if (cov.isEmpty() || cov.contains("spacer.gif")) continue;
                CoverCandidate c = new CoverCandidate();
                c.source = "Discogs";
                c.albumId = it.optString("id", "");
                String full = it.optString("title", "");
                int sep = full.indexOf(" - ");
                if (sep > 0) {
                    c.artist = full.substring(0, sep).replaceAll("\\s*\\(\\d+\\)$", "").trim();
                    c.title = full.substring(sep + 3).trim();
                } else {
                    c.title = full;
                }
                c.album = c.title;
                c.year = (it.optString("year", "") + " " + it.optString("country", "")).trim();
                c.thumbUrl = it.optString("thumb", cov);
                c.hdUrl = cov;
                out.add(c);
            }
        } catch (Throwable ignored) {}
    }

    public static class AlbumTrack {
        public int trackNum;
        public String title = "";
        public String artist = "";
        public long durationMs = 0;
    }

    public static class TrackMatch {
        public java.io.File file;
        public long localDurationMs = 0;
        public AlbumTrack matched; // null if no reliable match
        public boolean durationMatched = false;
        public boolean applyMeta = false;
    }

    /**
     * Fetches the official tracklist for a matched album candidate across all 5 supported sources.
     */
    public static List<AlbumTrack> fetchAlbumTracklist(CoverCandidate c) {
        List<AlbumTrack> out = new ArrayList<>();
        if (c == null || c.albumId == null || c.albumId.trim().isEmpty()) return out;
        String id = c.albumId.trim();
        try {
            if ("Apple iTunes".equals(c.source)) {
                String body = httpGet("https://itunes.apple.com/lookup?id=" + id + "&entity=song", false, null);
                if (body != null) {
                    JSONArray res = new JSONObject(body).optJSONArray("results");
                    if (res != null) {
                        for (int i = 0; i < res.length(); i++) {
                            JSONObject it = res.getJSONObject(i);
                            if (!"track".equals(it.optString("wrapperType"))) continue;
                            AlbumTrack t = new AlbumTrack();
                            t.trackNum = it.optInt("trackNumber", out.size() + 1);
                            t.title = it.optString("trackName", "");
                            t.artist = it.optString("artistName", "");
                            t.durationMs = it.optLong("trackTimeMillis", 0);
                            if (!t.title.isEmpty()) out.add(t);
                        }
                    }
                }
            } else if ("QQ 音乐".equals(c.source)) {
                String body = httpGet("https://c.y.qq.com/v8/fcg-bin/fcg_v8_album_info_cp.fcg?albummid=" + id + "&format=json",
                        false, "https://y.qq.com/");
                if (body != null) {
                    JSONObject data = new JSONObject(body).optJSONObject("data");
                    JSONArray list = (data != null) ? data.optJSONArray("list") : null;
                    if (list != null) {
                        for (int i = 0; i < list.length(); i++) {
                            JSONObject it = list.getJSONObject(i);
                            AlbumTrack t = new AlbumTrack();
                            t.trackNum = it.optInt("index_cd", i + 1);
                            if (t.trackNum <= 0) t.trackNum = i + 1;
                            t.title = it.optString("songname", "");
                            t.durationMs = it.optInt("interval", 0) * 1000L;
                            JSONArray singers = it.optJSONArray("singer");
                            if (singers != null && singers.length() > 0) {
                                t.artist = singers.getJSONObject(0).optString("name", "");
                            }
                            if (!t.title.isEmpty()) out.add(t);
                        }
                    }
                }
            } else if ("网易云音乐".equals(c.source)) {
                String body = httpGet("https://music.163.com/api/v1/album/" + id, false, "https://music.163.com/");
                if (body != null) {
                    JSONArray songs = new JSONObject(body).optJSONArray("songs");
                    if (songs != null) {
                        for (int i = 0; i < songs.length(); i++) {
                            JSONObject s = songs.getJSONObject(i);
                            AlbumTrack t = new AlbumTrack();
                            t.trackNum = s.optInt("no", i + 1);
                            if (t.trackNum <= 0) t.trackNum = i + 1;
                            t.title = s.optString("name", "");
                            t.durationMs = s.optLong("dt", 0);
                            JSONArray ar = s.optJSONArray("ar");
                            if (ar != null && ar.length() > 0) t.artist = ar.getJSONObject(0).optString("name", "");
                            if (!t.title.isEmpty()) out.add(t);
                        }
                    }
                }
            } else if ("Deezer".equals(c.source)) {
                String body = httpGet("https://api.deezer.com/album/" + id + "/tracks?limit=100", false, null);
                if (body != null) {
                    JSONArray data = new JSONObject(body).optJSONArray("data");
                    if (data != null) {
                        for (int i = 0; i < data.length(); i++) {
                            JSONObject it = data.getJSONObject(i);
                            AlbumTrack t = new AlbumTrack();
                            t.trackNum = it.optInt("track_position", i + 1);
                            t.title = it.optString("title", "");
                            t.durationMs = it.optInt("duration", 0) * 1000L;
                            JSONObject art = it.optJSONObject("artist");
                            if (art != null) t.artist = art.optString("name", "");
                            if (!t.title.isEmpty()) out.add(t);
                        }
                    }
                }
            } else if ("Discogs".equals(c.source)) {
                String body = httpGet("https://api.discogs.com/releases/" + id, true, null);
                if (body != null) {
                    JSONArray tl = new JSONObject(body).optJSONArray("tracklist");
                    if (tl != null) {
                        int idx = 1;
                        for (int i = 0; i < tl.length(); i++) {
                            JSONObject it = tl.getJSONObject(i);
                            String type = it.optString("type_", "track");
                            if ("heading".equals(type)) continue;
                            if ("index".equals(type)) {
                                String workTitle = it.optString("title", "").trim();
                                JSONArray subs = it.optJSONArray("sub_tracks");
                                if (subs != null) {
                                    for (int j = 0; j < subs.length(); j++) {
                                        JSONObject sub = subs.getJSONObject(j);
                                        if (!"track".equals(sub.optString("type_", "track"))) continue;
                                        String subTitle = sub.optString("title", "").trim();
                                        if (subTitle.isEmpty()) continue;
                                        AlbumTrack t = new AlbumTrack();
                                        t.trackNum = parseDiscogsTrackPos(sub.optString("position", ""), idx++);
                                        t.title = (!workTitle.isEmpty() && !subTitle.toLowerCase(Locale.US).contains(workTitle.toLowerCase(Locale.US)))
                                                ? (workTitle + " - " + subTitle) : subTitle;
                                        t.durationMs = parseMmSsMs(sub.optString("duration", ""));
                                        out.add(t);
                                    }
                                }
                                continue;
                            }
                            String title = it.optString("title", "").trim();
                            if (title.isEmpty()) continue;
                            AlbumTrack t = new AlbumTrack();
                            t.trackNum = parseDiscogsTrackPos(it.optString("position", ""), idx++);
                            t.title = title;
                            t.durationMs = parseMmSsMs(it.optString("duration", ""));
                            out.add(t);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static int parseDiscogsTrackPos(String pos, int fallback) {
        if (pos == null || pos.trim().isEmpty()) return fallback;
        String digits = pos.trim().replaceAll("^\\D+", "").replaceAll("\\D.*$", "");
        if (!digits.isEmpty()) {
            try {
                int v = Integer.parseInt(digits);
                if (v > 0) return v;
            } catch (Throwable ignored) {}
        }
        return fallback;
    }

    private static long parseMmSsMs(String s) {
        if (s == null || !s.contains(":")) return 0;
        try {
            String[] p = s.trim().split(":");
            if (p.length == 2) return (Long.parseLong(p[0]) * 60L + Long.parseLong(p[1])) * 1000L;
        } catch (Throwable ignored) {}
        return 0;
    }

    /**
     * 1-to-1 matches local audio files to an official album tracklist using exact duration + filename cues.
     */
    public static List<TrackMatch> matchLocalFilesToTracklist(List<java.io.File> localFiles, List<AlbumTrack> remoteTracks) {
        List<TrackMatch> results = new ArrayList<>();
        boolean[] used = new boolean[remoteTracks.size()];

        for (java.io.File f : localFiles) {
            TrackMatch tm = new TrackMatch();
            tm.file = f;
            tm.localDurationMs = FlacMetadataRewriter.readDurationMs(f);

            String baseName = f.getName().replaceFirst("\\.[^.]+$", "");
            String normLocal = normalizeFuzzy(baseName).toLowerCase(Locale.US);
            int leadingNum = extractLeadingTrackNum(baseName);

            int bestIdx = -1;
            int bestScore = 0;
            boolean bestDurOk = false;

            for (int j = 0; j < remoteTracks.size(); j++) {
                if (used[j]) continue;
                AlbumTrack rt = remoteTracks.get(j);
                int sc = 0;
                boolean durOk = false;

                if (tm.localDurationMs > 0 && rt.durationMs > 0) {
                    long diff = Math.abs(tm.localDurationMs - rt.durationMs);
                    if (diff <= 3000) { sc += 120; durOk = true; }
                    else if (diff <= 8000) { sc += 75; durOk = true; }
                    else if (diff <= 18000) { sc += 35; }
                }
                if (leadingNum > 0 && leadingNum == rt.trackNum) {
                    sc += 40;
                }
                String normRemote = normalizeFuzzy(rt.title).toLowerCase(Locale.US);
                if (!normRemote.isEmpty()) {
                    if (normLocal.contains(normRemote) || normRemote.contains(normLocal)) sc += 65;
                    else sc += tokenOverlapScore(normRemote, normLocal, 55);
                }
                if (sc > bestScore) {
                    bestScore = sc;
                    bestIdx = j;
                    bestDurOk = durOk;
                }
            }

            if (bestIdx >= 0 && bestScore >= 25) {
                used[bestIdx] = true;
                tm.matched = remoteTracks.get(bestIdx);
                tm.durationMatched = bestDurOk;
                tm.applyMeta = true;
            }
            results.add(tm);
        }
        return results;
    }

    private static int extractLeadingTrackNum(String name) {
        if (name == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(?:\\d+[-.])?(\\d{1,3})(?:\\s*[-._、\\s]|$)").matcher(name.trim());
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Throwable ignored) {}
        }
        return 0;
    }

    /**
     * Lightweight local visual similarity (0..100%) comparing two cover bitmaps via 16x16 RGB correlation.
     */
    public static int computeVisualSimilarity(Bitmap ref, Bitmap cand) {
        if (ref == null || cand == null || ref.isRecycled() || cand.isRecycled()) return -1;
        Bitmap a = null, b = null;
        try {
            a = Bitmap.createScaledBitmap(ref, 16, 16, true);
            b = Bitmap.createScaledBitmap(cand, 16, 16, true);
            int[] pa = new int[256];
            int[] pb = new int[256];
            a.getPixels(pa, 0, 16, 0, 0, 16, 16);
            b.getPixels(pb, 0, 16, 0, 0, 16, 16);
            long diffSum = 0;
            for (int i = 0; i < 256; i++) {
                int ca = pa[i], cb = pb[i];
                diffSum += Math.abs(((ca >> 16) & 0xFF) - ((cb >> 16) & 0xFF));
                diffSum += Math.abs(((ca >> 8) & 0xFF) - ((cb >> 8) & 0xFF));
                diffSum += Math.abs((ca & 0xFF) - (cb & 0xFF));
            }
            double normDiff = diffSum / (256.0 * 3.0 * 255.0);
            int sim = (int) Math.round((1.0 - normDiff) * 100.0);
            return Math.max(0, Math.min(100, sim));
        } catch (Throwable t) {
            return -1;
        } finally {
            if (a != null && a != ref) a.recycle();
            if (b != null && b != cand) b.recycle();
        }
    }

    private static String joinNonEmpty(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p != null && !p.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(p);
            }
        }
        return sb.toString();
    }

    public static boolean fetchCandidateImageAndSize(CoverCandidate c) {
        if (c == null || c.hdUrl == null || c.hdUrl.isEmpty()) return false;
        boolean isDiscogs = "Discogs".equals(c.source);
        DownloadedCover dc = downloadBaseline800(c.hdUrl, isDiscogs);
        if (dc == null) {
            // Brief retry for transient Wi-Fi / background wake hiccups
            try { Thread.sleep(600); } catch (InterruptedException ignored) {}
            dc = downloadBaseline800(c.hdUrl, isDiscogs);
        }
        if (dc == null && c.thumbUrl != null && !c.thumbUrl.equals(c.hdUrl)) {
            dc = downloadBaseline800(c.thumbUrl, isDiscogs);
        }
        if (dc == null) return false;
        c.hdWidth = dc.origWidth;
        c.hdHeight = dc.origHeight;
        c.thumbBitmap = dc.previewBitmap;
        c.cachedDownload = dc;
        return true;
    }

    public static DownloadedCover downloadBaseline800(String urlStr, boolean isDiscogs) {
        String ref = urlStr.contains("gtimg.cn") ? "https://y.qq.com/" : "https://music.163.com/";
        byte[] raw = httpGetBytes(urlStr, isDiscogs, ref);
        if (raw == null) return null;
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, b);
        if (b.outWidth <= 0 || b.outHeight <= 0) return null;

        int origW = b.outWidth;
        int origH = b.outHeight;
        int maxTarget = 1000;
        int s = 1;
        while ((origW / (s * 2)) >= maxTarget || (origH / (s * 2)) >= maxTarget) s *= 2;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = s;
        Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
        if (bmp == null) return null;

        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w > maxTarget || h > maxTarget) {
            float ratio = Math.min((float) maxTarget / w, (float) maxTarget / h);
            int tw = Math.max(1, Math.round(w * ratio));
            int th = Math.max(1, Math.round(h * ratio));
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, tw, th, true);
            if (scaled != bmp) bmp.recycle();
            bmp = scaled;
        }

        ByteArrayOutputStream jpegOut = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, jpegOut);
        DownloadedCover dc = new DownloadedCover();
        dc.baselineJpeg = jpegOut.toByteArray();
        dc.origWidth = origW;
        dc.origHeight = origH;
        dc.outWidth = bmp.getWidth();
        dc.outHeight = bmp.getHeight();
        dc.previewBitmap = bmp;
        return dc;
    }

    private static String httpGet(String urlStr, boolean isDiscogs, String referer) {
        byte[] b = httpGetBytes(urlStr, isDiscogs, referer);
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    private static String httpPostForm(String urlStr, String formBody, String referer) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            if (referer != null) conn.setRequestProperty("Referer", referer);
            byte[] payload = formBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            if (conn.getResponseCode() == 200) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                InputStream in = conn.getInputStream();
                while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
                return baos.toString("UTF-8");
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static byte[] httpGetBytes(String urlStr, boolean isDiscogs, String referer) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36");
            if (referer != null) conn.setRequestProperty("Referer", referer);
            if (isDiscogs && hasDiscogsToken()) {
                conn.setRequestProperty("Authorization", "Discogs token=" + discogsToken);
            }
            if (conn.getResponseCode() == 200) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                InputStream in = conn.getInputStream();
                while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
                return baos.toByteArray();
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }
}
