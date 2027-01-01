package com.fox.ysmu.model.catalog;

/** Upstream model/service/CatalogGlob.java:3-27. Only * and ? are special, including across '/'. */
public final class CatalogGlob {

    private CatalogGlob() {}

    public static boolean matches(String pattern, String path) {
        int[] tokens = pattern.codePoints()
            .toArray();
        int[] input = path.codePoints()
            .toArray();
        int p = 0, i = 0, star = -1, retry = 0;
        while (i < input.length) {
            if (p < tokens.length && (tokens[p] == '?' || tokens[p] == input[i])) {
                p++;
                i++;
            } else if (p < tokens.length && tokens[p] == '*') {
                star = p++;
                retry = i;
            } else if (star >= 0) {
                p = star + 1;
                i = ++retry;
            } else {
                return false;
            }
        }
        while (p < tokens.length && tokens[p] == '*') p++;
        return p == tokens.length;
    }
}
