package better.jagexlauncher.launcher.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds the code of one launcher page in another one, by its field names and texts and by their order. It first looks where
 * the most rare tokens and rare rows of tokens come back, and then compares the code there token by token.
 */
final class PageSearch {

    /** This many tokens before and after the code count too. */
    private static final int CONTEXT = 40;
    private static final int SPARE = 70;
    private static final int BUCKET = 32;
    private static final int MAX_HITS = 300;

    /** A place in the new page. */
    static final class Place {
        /** For each token from {@link #first} in the old page: the one in the new page, or -1. */
        int[] to;
        int first;
        /** How much of the old code is there, from 0 to 1. */
        double score;

        int of(int oldToken) {
            int i = oldToken - first;
            return i < 0 || i >= to.length ? -1 : to[i];
        }
    }

    final PageTokens old;
    final PageTokens now;
    private final Map<String, Integer> ids = new HashMap<>();
    private final int[] oldIds;
    private final int[] newIds;
    private final long[] newRows;
    private final double[] weight;

    PageSearch(PageTokens old, PageTokens now) {
        this.old = old;
        this.now = now;
        oldIds = ids(old);
        newIds = ids(now);
        newRows = rows(newIds);
        int[] uses = new int[ids.size()];
        for (int id : oldIds) {
            uses[id]++;
        }
        weight = new double[uses.length];
        for (Map.Entry<String, Integer> e : ids.entrySet()) {
            int id = e.getValue();
            // A short name says nothing, and a text or field that is used once says the most.
            weight[id] = e.getKey().equals(PageTokens.NAME) ? 0.05
                : 0.05 + Math.log((double) oldIds.length / Math.max(1, uses[id])) / Math.log(oldIds.length);
        }
    }

    private int[] ids(PageTokens page) {
        int[] out = new int[page.count];
        for (int i = 0; i < out.length; i++) {
            Integer known = ids.putIfAbsent(page.key[i], ids.size());
            out[i] = known == null ? ids.size() - 1 : known;
        }
        return out;
    }

    /** A number for every four tokens in a row. */
    private static long[] rows(int[] ids) {
        long[] out = new long[ids.length];
        for (int i = 0; i + 4 <= ids.length; i++) {
            long h = 1;
            for (int k = 0; k < 4; k++) {
                h = (h + ids[i + k]) * 0x9E3779B97F4A7C15L;
            }
            out[i] = h ^ h >>> 32;
        }
        return out;
    }

    boolean same(int oldToken, int newToken) {
        return newToken >= 0 && oldIds[oldToken] == newIds[newToken];
    }

    /** The places that look like tokens {@code from} to {@code to} of the old page, the best first. */
    List<Place> find(int from, int to) {
        int a = Math.max(0, from - CONTEXT);
        int b = Math.min(old.count, to + CONTEXT);
        int[] part = Arrays.copyOfRange(oldIds, a, b);
        List<Integer> starts = starts(part);
        List<Place> places = new ArrayList<>();
        for (int start : starts) {
            Place p = compare(part, a, from, to, Math.max(0, start - SPARE), Math.min(now.count, start + part.length + SPARE));
            // Two starts can lead to the same place.
            if (places.stream().noneMatch(q -> overlap(p, q))) {
                places.add(p);
            } else if (places.removeIf(q -> overlap(p, q) && q.score < p.score)) {
                places.add(p);
            }
        }
        places.sort((x, y) -> Double.compare(y.score, x.score));
        return places;
    }

    private static boolean overlap(Place p, Place q) {
        int same = 0;
        for (int i = 0; i < p.to.length; i++) {
            if (p.to[i] >= 0 && p.to[i] == q.to[i]) {
                same++;
            }
        }
        return same > 0;
    }

    private List<Integer> starts(int[] part) {
        long[] rows = rows(part);
        Map<Long, List<Integer>> wanted = new HashMap<>();
        boolean[] maybe = new boolean[1 << 16];
        for (int i = 0; i < part.length; i++) {
            // Negative: a single token.
            long single = -1L - part[i];
            wanted.computeIfAbsent(single, k -> new ArrayList<>()).add(i);
            maybe[(int) (single & 0xFFFF)] = true;
            if (i + 4 <= part.length) {
                wanted.computeIfAbsent(rows[i], k -> new ArrayList<>()).add(i);
                maybe[(int) (rows[i] & 0xFFFF)] = true;
            }
        }
        Map<Long, List<Integer>> hits = new HashMap<>();
        for (int j = 0; j < newIds.length; j++) {
            hit(wanted, maybe, hits, -1L - newIds[j], j);
            hit(wanted, maybe, hits, newRows[j], j);
        }
        Map<Integer, Double> votes = new HashMap<>();
        hits.forEach((what, where) -> {
            if (where.size() > MAX_HITS) {
                return;
            }
            double vote = Math.log((double) newIds.length / where.size()) - 5;
            for (int i : wanted.get(what)) {
                where.stream().map(j -> Math.floorDiv(j - i, BUCKET)).distinct()
                    .forEach(bucket -> votes.merge(bucket, vote, Double::sum));
            }
        });
        List<Integer> best = new ArrayList<>(votes.keySet());
        Map<Integer, Double> total = new HashMap<>();
        best.forEach(v -> total.put(v, votes.get(v) + 0.9 * Math.max(votes.getOrDefault(v - 1, 0.0), votes.getOrDefault(v + 1, 0.0))));
        best.sort(Collections.reverseOrder(java.util.Comparator.<Integer>comparingDouble(total::get)));
        List<Integer> out = new ArrayList<>();
        for (int bucket : best) {
            if (out.stream().noneMatch(o -> Math.abs(o / BUCKET - bucket) <= 1)) {
                out.add(bucket * BUCKET);
            }
            if (out.size() == 6) {
                break;
            }
        }
        return out;
    }

    private static void hit(Map<Long, List<Integer>> wanted, boolean[] maybe, Map<Long, List<Integer>> hits, long what, int at) {
        if (maybe[(int) (what & 0xFFFF)] && wanted.containsKey(what)) {
            List<Integer> where = hits.computeIfAbsent(what, k -> new ArrayList<>());
            if (where.size() <= MAX_HITS) {
                where.add(at);
            }
        }
    }

    /** Puts {@code part} next to tokens {@code lo} to {@code hi} of the new page so that as much as possible is the same. */
    private Place compare(int[] part, int first, int from, int to, int lo, int hi) {
        int n = part.length;
        int m = hi - lo;
        final double other = -0.25;
        final double open = -0.5;
        final double more = -0.02;
        // best[k][i][j]: tokens i and j next to each other (0), i is gone (1), j is new (2)
        float[][][] best = new float[3][n + 1][m + 1];
        byte[][][] back = new byte[3][n + 1][m + 1];
        for (int k = 1; k < 3; k++) {
            for (float[] row : best[k]) {
                Arrays.fill(row, -1e6f);
            }
        }
        double top = 0;
        int ti = 0;
        int tj = 0;
        for (int i = 1; i <= n; i++) {
            for (int j = 1; j <= m; j++) {
                double s = part[i - 1] == newIds[lo + j - 1] ? weight[part[i - 1]] : other;
                double p = 0;
                byte b = 3; // starts here
                for (byte k = 0; k < 3; k++) {
                    if (best[k][i - 1][j - 1] > p) {
                        p = best[k][i - 1][j - 1];
                        b = k;
                    }
                }
                best[0][i][j] = (float) (p + s);
                back[0][i][j] = b;
                gap(best, back, 1, i, j, i - 1, j, open, more);
                gap(best, back, 2, i, j, i, j - 1, open, more);
                if (p + s > top) {
                    top = p + s;
                    ti = i;
                    tj = j;
                }
            }
        }
        Place place = new Place();
        place.first = first;
        place.to = new int[n];
        Arrays.fill(place.to, -1);
        int k = 0;
        for (int i = ti, j = tj; i > 0 && j > 0 && k != 3;) {
            byte b = back[k][i][j];
            if (k == 0) {
                place.to[i - 1] = lo + j - 1;
                i--;
                j--;
            } else if (k == 1) {
                i--;
            } else {
                j--;
            }
            k = b;
        }
        double all = 0;
        double same = 0;
        for (int i = 0; i < n; i++) {
            // The code itself counts double.
            double w = weight[part[i]] * (first + i >= from && first + i < to ? 2 : 1);
            all += w;
            same += place.to[i] >= 0 && newIds[place.to[i]] == part[i] ? w : 0;
        }
        place.score = same / all;
        return place;
    }

    private static void gap(float[][][] best, byte[][][] back, int k, int i, int j, int pi, int pj, double open, double more) {
        double fresh = best[0][pi][pj] + open;
        double longer = best[k][pi][pj] + more;
        best[k][i][j] = (float) Math.max(fresh, longer);
        back[k][i][j] = (byte) (fresh >= longer ? 0 : k);
    }
}
