package com.walkman.cdplayer;

import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Optical Drive Read Offset Correction Database (AccurateRip convention, in 4-byte stereo samples).
 *
 * Resolution priority:
 * 1. User manual override (saved per drive model in SharedPreferences)
 * 2. Cached online match from official AccurateRip driveoffsets.htm
 * 3. Built-in verified offline table (Hitachi-LG / HL-DT-ST, Pioneer, ASUS, TSSTcorp, Lite-On, Optiarc, Matshita, Plextor)
 * 4. Default 0 (unmatched)
 */
public class DriveOffsetDb {

    private static final String TAG = "DriveOffsetDb";
    private static final String PREF_MANUAL_PREFIX = "offset_manual_";
    private static final String PREF_AR_PREFIX = "offset_ar_";

    public static class OffsetResult {
        public final int offsetSamples;
        public final String sourceLabel;
        public final boolean matched;

        public OffsetResult(int offsetSamples, String sourceLabel, boolean matched) {
            this.offsetSamples = offsetSamples;
            this.sourceLabel = sourceLabel;
            this.matched = matched;
        }

        public String formattedOffset() {
            if (offsetSamples > 0) return "+" + offsetSamples;
            return String.valueOf(offsetSamples);
        }
    }

    private static class Rule {
        final String vendorHint; // empty = match any vendor
        final String modelPrefix;
        final int offset;

        Rule(String vendorHint, String modelPrefix, int offset) {
            this.vendorHint = vendorHint;
            this.modelPrefix = modelPrefix;
            this.offset = offset;
        }
    }

    // Verified AccurateRip Read Offset Correction values (in stereo samples)
    private static final Rule[] BUILTIN_RULES = new Rule[]{
            // --- Hitachi-LG (HL-DT-ST / LG Electronics) ---
            // Older GSA / GDR / GCC chipsets (check before modern HL-DT-ST rules)
            new Rule("HLDTST", "GSA416", 667),
            new Rule("HLDTST", "GSA412", 667),
            new Rule("HLDTST", "GSA408", 667),
            new Rule("HLDTST", "GSAH10", 667),
            new Rule("HLDTST", "GSAH12", 667),
            new Rule("HLDTST", "GSAH20", 667),
            new Rule("HLDTST", "GSAH22", 667),
            new Rule("HLDTST", "GSAH42", 667),
            new Rule("HLDTST", "GSAH44", 667),
            new Rule("HLDTST", "GDR816", 102),
            // Modern Hitachi-LG SATA / Slim USB DVD & Blu-ray writers (+6)
            new Rule("HLDTST", "GH24", 6),
            new Rule("HLDTST", "GH22", 6),
            new Rule("HLDTST", "GH20", 6),
            new Rule("HLDTST", "GP65", 6),
            new Rule("HLDTST", "GP60", 6),
            new Rule("HLDTST", "GP57", 6),
            new Rule("HLDTST", "GP50", 6),
            new Rule("HLDTST", "GP96", 6),
            new Rule("HLDTST", "GP95", 6),
            new Rule("HLDTST", "GT10", 6),
            new Rule("HLDTST", "GT20", 6),
            new Rule("HLDTST", "GT30", 6),
            new Rule("HLDTST", "GT40", 6),
            new Rule("HLDTST", "GT50", 6),
            new Rule("HLDTST", "GT80", 6),
            new Rule("HLDTST", "GTC0", 6),
            new Rule("HLDTST", "GU40", 6),
            new Rule("HLDTST", "GU70", 6),
            new Rule("HLDTST", "GU90", 6),
            new Rule("HLDTST", "GUD0", 6),
            new Rule("HLDTST", "GUD1", 6),
            new Rule("HLDTST", "GUE0", 6),
            new Rule("HLDTST", "GUE1", 6),
            new Rule("HLDTST", "BP50", 6),
            new Rule("HLDTST", "BP55", 6),
            new Rule("HLDTST", "BP60", 6),
            new Rule("HLDTST", "BH14", 6),
            new Rule("HLDTST", "BH16", 6),
            new Rule("HLDTST", "WH14", 6),
            new Rule("HLDTST", "WH16", 6),
            new Rule("HLDTST", "BU40", 6),
            new Rule("HLDTST", "BU50", 6),
            new Rule("HLDTST", "CA10", 6),
            new Rule("HLDTST", "CT10", 6),
            new Rule("HLDTST", "CT21", 6),
            new Rule("HLDTST", "CT40", 6),
            new Rule("HLDTST", "DUA", 6),
            new Rule("HLDTST", "GSAH5", 6),
            new Rule("HLDTST", "GSAT", 6),
            new Rule("HLDTST", "GX", 6), // Apple SuperDrive (LG OEM)

            // --- Pioneer ---
            new Rule("PIONEER", "BDR", 667),
            new Rule("PIONEER", "DVR219", 6),
            new Rule("PIONEER", "DVR221", 6),
            new Rule("PIONEER", "DVRS21", 6),
            new Rule("PIONEER", "DVR216", 667),
            new Rule("PIONEER", "DVR215", 667),
            new Rule("PIONEER", "DVR212", 667),
            new Rule("PIONEER", "DVR11", 667),

            // --- ASUS ---
            new Rule("ASUS", "BW16D1", 6),
            new Rule("ASUS", "BW12B1", 6),
            new Rule("ASUS", "BC12B1", 6),
            new Rule("ASUS", "DRW24", 6),
            new Rule("ASUS", "SDRW08", 6),
            new Rule("ASUS", "SBW06", 6),

            // --- TSSTcorp (Toshiba-Samsung) ---
            new Rule("TSSTCORP", "SH224", 6),
            new Rule("TSSTCORP", "SH222", 6),
            new Rule("TSSTCORP", "SHS223", 6),
            new Rule("TSSTCORP", "SE208", 6),
            new Rule("TSSTCORP", "SE218", 6),
            new Rule("TSSTCORP", "SE506", 6),
            new Rule("TSSTCORP", "SN208", 6),
            new Rule("TSSTCORP", "SU208", 6),

            // --- Lite-On / ATAPI / PLDS ---
            new Rule("", "IHAS", 6),
            new Rule("", "IHBS", 6),
            new Rule("", "EBAS", 6),
            new Rule("", "EBAU", 6),
            new Rule("PLDS", "DH16", 6),
            new Rule("PLDS", "DH24", 6),
            new Rule("PLDS", "DS8A", 6),
            new Rule("PLDS", "DU8A", 6),

            // --- Sony Optiarc ---
            new Rule("OPTIARC", "AD7280", 48),
            new Rule("OPTIARC", "AD7260", 48),
            new Rule("OPTIARC", "AD7240", 48),
            new Rule("OPTIARC", "AD7200", 48),
            new Rule("OPTIARC", "AD7170", 48),
            new Rule("OPTIARC", "AD5280", 48),
            new Rule("OPTIARC", "AD5260", 48),
            new Rule("OPTIARC", "AD7740", 48),
            new Rule("OPTIARC", "AD7710", 48),
            new Rule("OPTIARC", "AD7580", 48),

            // --- Panasonic / Matshita ---
            new Rule("MATSHITA", "UJ8", 102),
            new Rule("MATSHITA", "UJ240", 102),
            new Rule("MATSHITA", "UJ260", 102),
            new Rule("MATSHITA", "UJ272", 102),

            // --- Plextor ---
            new Rule("PLEXTOR", "PX716", 30),
            new Rule("PLEXTOR", "PX760", 30),
            new Rule("PLEXTOR", "PX755", 30),
            new Rule("PLEXTOR", "PX712", 30),
            new Rule("PLEXTOR", "PX891", 6),
            new Rule("PLEXTOR", "PX890", 6),
            new Rule("PLEXTOR", "PXL890", 6),
            new Rule("PLEXTOR", "PXB950", 6),
    };

    public static OffsetResult resolveOffline(SharedPreferences prefs, String driveModel) {
        if (driveModel == null || driveModel.trim().isEmpty() || "USB CD-ROM".equals(driveModel)) {
            return new OffsetResult(0, "未连接光驱 (默认 0)", false);
        }
        String key = normalizeKey(driveModel);

        // 1. User manual override
        if (prefs != null && prefs.contains(PREF_MANUAL_PREFIX + key)) {
            int val = prefs.getInt(PREF_MANUAL_PREFIX + key, 0);
            return new OffsetResult(val, "手动设定", true);
        }

        // 2. Cached online AccurateRip lookup
        if (prefs != null && prefs.contains(PREF_AR_PREFIX + key)) {
            int val = prefs.getInt(PREF_AR_PREFIX + key, 0);
            return new OffsetResult(val, "AccurateRip 官方库", true);
        }

        // 3. Built-in verified offline table
        Integer builtin = matchBuiltin(driveModel);
        if (builtin != null) {
            return new OffsetResult(builtin, "内置型号库预置", true);
        }

        return new OffsetResult(0, "未命中型号库 (默认 0)", false);
    }

    public static boolean hasManualOverride(SharedPreferences prefs, String driveModel) {
        if (prefs == null || driveModel == null) return false;
        return prefs.contains(PREF_MANUAL_PREFIX + normalizeKey(driveModel));
    }

    public static void saveManualOverride(SharedPreferences prefs, String driveModel, Integer offsetSamples) {
        if (prefs == null || driveModel == null || driveModel.trim().isEmpty()) return;
        String key = PREF_MANUAL_PREFIX + normalizeKey(driveModel);
        if (offsetSamples == null) {
            prefs.edit().remove(key).apply();
        } else {
            prefs.edit().putInt(key, offsetSamples).apply();
        }
    }

    /**
     * Queries the official AccurateRip Drive Offsets HTML table online and caches any match locally.
     * Should be called from a background thread.
     */
    public static OffsetResult lookupOnlineAccurateRip(SharedPreferences prefs, String driveModel) {
        if (driveModel == null || driveModel.trim().isEmpty() || "USB CD-ROM".equals(driveModel)) {
            return resolveOffline(prefs, driveModel);
        }
        if (hasManualOverride(prefs, driveModel)) {
            return resolveOffline(prefs, driveModel);
        }

        String key = normalizeKey(driveModel);
        if (prefs != null && prefs.contains(PREF_AR_PREFIX + key)) {
            return resolveOffline(prefs, driveModel);
        }

        String html = downloadPage("https://www.accuraterip.com/driveoffsets.htm");
        if (html == null) {
            html = downloadPage("http://www.accuraterip.com/driveoffsets.htm");
        }
        if (html == null) {
            return resolveOffline(prefs, driveModel);
        }

        Integer matchedOffset = parseAccurateRipHtml(html, driveModel);
        if (matchedOffset != null) {
            if (prefs != null) {
                prefs.edit().putInt(PREF_AR_PREFIX + key, matchedOffset).apply();
            }
            return new OffsetResult(matchedOffset, "AccurateRip 官方库", true);
        }
        return resolveOffline(prefs, driveModel);
    }

    private static Integer matchBuiltin(String driveModel) {
        String normFull = normalizeKey(driveModel);
        String modelCore = extractModelCore(driveModel);
        for (Rule r : BUILTIN_RULES) {
            if (!r.vendorHint.isEmpty() && !normFull.contains(r.vendorHint)) {
                continue;
            }
            if (modelCore.contains(r.modelPrefix) || normFull.contains(r.modelPrefix)) {
                return r.offset;
            }
        }
        return null;
    }

    private static Integer parseAccurateRipHtml(String html, String driveModel) {
        List<String> modelTokens = extractSignificantModelTokens(driveModel);
        if (modelTokens.isEmpty()) return null;

        String normFull = normalizeKey(driveModel);
        List<String> vendorAliases = getAccurateRipVendorAliases(normFull);

        // AccurateRip table rows: <tr><td>Vendor - Model</td><td>+6</td><td>...</td></tr>
        Pattern rowPattern = Pattern.compile(
                "<tr[^>]*>\\s*<td[^>]*>(.*?)</td>\\s*<td[^>]*>(.*?)</td>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        Matcher m = rowPattern.matcher(html);

        Integer bestOffset = null;
        int bestScore = -1;

        while (m.find()) {
            String cellName = stripTags(m.group(1)).trim();
            String cellOffset = stripTags(m.group(2)).trim();
            if (cellName.isEmpty() || cellOffset.isEmpty()) continue;
            if (cellOffset.toLowerCase(Locale.US).contains("purged")) continue;

            Integer parsedOffset = parseSignedInt(cellOffset);
            if (parsedOffset == null) continue;

            String normRow = normalizeKey(cellName);
            boolean allTokensMatch = true;
            for (String tok : modelTokens) {
                if (!normRow.contains(tok)) {
                    allTokensMatch = false;
                    break;
                }
            }
            if (!allTokensMatch) continue;

            int score = 10;
            for (String alias : vendorAliases) {
                if (normRow.contains(alias)) {
                    score += 10;
                    break;
                }
            }
            // Prefer exact length closeness
            if (score > bestScore) {
                bestScore = score;
                bestOffset = parsedOffset;
            }
        }
        return bestOffset;
    }

    private static List<String> getAccurateRipVendorAliases(String normDrive) {
        List<String> aliases = new ArrayList<>();
        if (normDrive.contains("HLDTST") || normDrive.contains("HITACHI")) {
            aliases.add("LGELECTRONICS");
            aliases.add("HLDTST");
            aliases.add("HITACHI");
        } else if (normDrive.contains("MATSHITA")) {
            aliases.add("PANASONIC");
            aliases.add("MATSHITA");
        } else if (normDrive.contains("JLMS")) {
            aliases.add("LITEON");
            aliases.add("JLMS");
        } else if (normDrive.contains("TSSTCORP")) {
            aliases.add("TSSTCORP");
            aliases.add("SAMSUNG");
            aliases.add("TOSHIBA");
        } else if (normDrive.contains("OPTIARC")) {
            aliases.add("OPTIARC");
            aliases.add("SONY");
            aliases.add("NEC");
        } else if (normDrive.contains("PIONEER")) {
            aliases.add("PIONEER");
        } else if (normDrive.contains("ASUS")) {
            aliases.add("ASUS");
        } else if (normDrive.contains("PLEXTOR")) {
            aliases.add("PLEXTOR");
        } else if (normDrive.contains("PLDS") || normDrive.contains("LITEON")) {
            aliases.add("LITEON");
            aliases.add("PLDS");
        }
        return aliases;
    }

    private static List<String> extractSignificantModelTokens(String driveModel) {
        List<String> tokens = new ArrayList<>();
        String[] parts = driveModel.toUpperCase(Locale.US).split("[\\s_/]+");
        for (int i = 0; i < parts.length; i++) {
            String clean = parts[i].replaceAll("[^A-Z0-9]", "");
            if (clean.length() < 4) continue;
            // Skip generic descriptor words & vendor prefixes
            if (clean.equals("HLDTST") || clean.equals("DVDRAM") || clean.equals("DVDRW")
                    || clean.equals("DVDROM") || clean.equals("CDDVDW") || clean.equals("BDRE")
                    || clean.equals("BDROM") || clean.equals("COMBO") || clean.equals("ATAPI")
                    || clean.equals("TSSTCORP") || clean.equals("OPTIARC") || clean.equals("MATSHITA")
                    || clean.equals("PIONEER") || clean.equals("PLEXTOR") || clean.equals("ASUS")
                    || clean.equals("PLDS") || clean.equals("LITEON") || clean.equals("SONY")
                    || clean.equals("HITACHI") || clean.equals("USB")) {
                continue;
            }
            // Prefer tokens containing digits (actual model numbers like GH24NS95, GP65NB60, BU40N)
            if (clean.matches(".*\\d.*")) {
                tokens.add(clean);
            }
        }
        return tokens;
    }

    private static String extractModelCore(String driveModel) {
        StringBuilder sb = new StringBuilder();
        for (String t : extractSignificantModelTokens(driveModel)) {
            sb.append(t);
        }
        return sb.length() > 0 ? sb.toString() : normalizeKey(driveModel);
    }

    private static String normalizeKey(String s) {
        return s.toUpperCase(Locale.US).replaceAll("[^A-Z0-9]", "");
    }

    private static String stripTags(String html) {
        return html.replaceAll("<[^>]+>", "").replace("&nbsp;", " ").replace("&amp;", "&");
    }

    private static Integer parseSignedInt(String s) {
        try {
            String cleaned = s.replaceAll("[^0-9+\\-]", "");
            if (cleaned.isEmpty() || "+".equals(cleaned) || "-".equals(cleaned)) return null;
            return Integer.parseInt(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String downloadPage(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", "WalkmanCD/2.1 (Android)");
            if (conn.getResponseCode() != 200) return null;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.ISO_8859_1))) {
                StringBuilder sb = new StringBuilder(262144);
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
                return sb.toString();
            }
        } catch (Throwable t) {
            Log.w(TAG, "AccurateRip fetch note (" + urlStr + "): " + t.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
