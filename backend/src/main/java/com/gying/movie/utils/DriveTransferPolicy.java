package com.gying.movie.utils;

import com.gying.movie.entity.MovieMetadata;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

/** Shared destination policy. Origin links and existing data do not authorize a new transfer. */
public final class DriveTransferPolicy {
    public static final String CODE = "QUARK_DOMESTIC_TRANSFER_DISABLED";
    public static final String MESSAGE = "当前转存规则禁止国产资源使用夸克，请选择百度或迅雷";
    public static final String REGION_UNKNOWN_CODE = "QUARK_REGION_UNVERIFIED";
    public static final String REGION_UNKNOWN_MESSAGE = "产地未核实，暂不使用夸克转存，请选择百度或迅雷";
    private static final Set<String> DOMESTIC = Set.of("cn", "chn", "prc", "china", "peoplesrepublicofchina",
            "mainlandchina", "chinamainland", "chinesemainland", "中国", "中國", "中华人民共和国", "中華人民共和國", "中国大陆", "中國大陸", "大陆", "大陸", "内地", "內地", "中国内地", "中國內地", "国产", "國產",
            "hk", "hkg", "hongkong", "hongkongchina", "chinahongkong", "hongkongsarchina", "hongkongsar", "中国香港", "中國香港", "香港", "香港特别行政区", "香港特別行政區", "中国香港特别行政区", "中國香港特別行政區",
            "tw", "twn", "taiwan", "taiwanchina", "chinataiwan", "中国台湾", "中國台灣", "中国台灣", "中國台湾", "台湾", "台灣", "臺灣", "中国臺灣", "中國臺灣",
            "mo", "mac", "macao", "macau", "macaochina", "macauchina", "chinamacao", "chinamacau", "macaosarchina", "macausarchina", "中国澳门", "中國澳門", "澳门", "澳門", "澳门特别行政区", "澳門特別行政區", "中国澳门特别行政区", "中國澳門特別行政區");
    private static final Set<String> UNVERIFIED = Set.of("unknown", "未知", "未填写", "未注明", "其他", "其它", "不详", "不詳",
            "未标注", "未提供", "null", "na", "none", "other", "others", "undetermined", "notspecified");
    private DriveTransferPolicy() { }

    public static boolean isDomestic(MovieMetadata movie) {
        if (movie == null || movie.getRegions() == null) return false;
        for (String region : movie.getRegions()) {
            if (DOMESTIC.contains(normalize(region))) return true;
            for (String token : (region == null ? "" : region).split("[/／,，;；|、()（）\\[\\]{}]+")) {
                if (DOMESTIC.contains(normalize(token))) return true;
            }
        }
        return false;
    }

    public static boolean allowed(MovieMetadata movie, String provider) {
        if (!"QUARK".equalsIgnoreCase(provider == null ? "" : provider.trim())) return true;
        return movie != null && movie.getRegions() != null && movie.getRegions().stream()
                .anyMatch(region -> region != null && !normalize(region).isBlank() && !UNVERIFIED.contains(normalize(region)))
                && !isDomestic(movie);
    }

    /** QQ temporary tasks use their own short-lived scope; permanent collection keeps the region restriction. */
    public static boolean allowedQqTemporary(MovieMetadata movie, String provider) {
        if (!"QUARK".equalsIgnoreCase(provider == null ? "" : provider.trim())) return allowed(movie, provider);
        return movie != null && movie.getDeletedAt() == null && !"DELETED".equalsIgnoreCase(movie.getStatus());
    }

    public static void requireQqTemporaryAllowed(MovieMetadata movie, String provider) {
        if (!allowedQqTemporary(movie, provider)) {
            throw new IllegalStateException("QQ_TEMPORARY_RESOURCE_UNAVAILABLE: resource metadata is unavailable");
        }
    }

    public static String userMessage(MovieMetadata movie, String provider) {
        if (allowed(movie, provider)) return "";
        return isDomestic(movie) ? MESSAGE : REGION_UNKNOWN_MESSAGE;
    }

    public static void requireAllowed(MovieMetadata movie, String provider) {
        if (!allowed(movie, provider)) throw new IllegalStateException(
                (isDomestic(movie) ? CODE : REGION_UNKNOWN_CODE) + ": " + userMessage(movie, provider));
    }

    private static String normalize(String value) {
        return value == null ? "" : Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{S}\\p{Z}\\p{C}\\s]+", "");
    }
}
