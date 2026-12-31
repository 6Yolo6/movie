package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IResourceLinkService;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** A GYING resource ID can be shown on several movie pages. A page match is not exclusive ownership. */
public final class GyingPublicationScope {
    private static final Set<String> BINDINGS = Set.of("RESOURCE_BINDING", "COLLECTION_BINDING");
    private static final Set<String> REMOTE = Set.of("GYING", "GYING_PUBLISHED");
    private static final Pattern COLLECTION = Pattern.compile(
            "合集|合辑|合輯|全套|套装|系列电影|全系列|全季|多季|[2-9二两三四五六七八九十]部曲"
            + "|(?<![\\d第])(?:[2-9]|\\d{2,}|[两二三四五六七八九十百]+)\\s*(?:部|季全|films?\\b|movies?\\b)"
            + "|\\b(?:collection|anthology|box[ -]?set|trilogy|duology|filmography)\\b"
            + "|\\d+\\s*[-~至到]\\s*\\d+\\s*(?:季|部)", Pattern.CASE_INSENSITIVE);

    private GyingPublicationScope() {}

    public static boolean collectionTitle(String title) {
        return title != null && COLLECTION.matcher(Normalizer.normalize(title, Normalizer.Form.NFKC)).find();
    }

    public static boolean shared(IResourceLinkService links, ResourceLink link) {
        return shared(links, link, null, null, null);
    }

    /** Include other roots as well as their children. A historical association is reason to stop for review. */
    public static boolean shared(IResourceLinkService links, ResourceLink link,
            String remoteId, String remoteUrl, String remoteTitle) {
        if (collectionTitle(remoteTitle)) return true;
        Set<String> urls = new LinkedHashSet<>();
        Set<String> ids = new LinkedHashSet<>();
        if (link != null) {
            String source = Objects.toString(link.getSource(), "");
            if (BINDINGS.contains(source) || collectionTitle(link.getName()) || collectionTitle(link.getVersionNote())) {
                return true;
            }
            addUrl(urls, link.getUrl());
            if (REMOTE.contains(source) && link.getSourceRef() != null && !link.getSourceRef().isBlank()) {
                ids.add(link.getSourceRef());
            }
        }
        addUrl(urls, remoteUrl);
        if (remoteId != null && !remoteId.isBlank()) ids.add(remoteId);
        if (urls.isEmpty() && ids.isEmpty() && (link == null || link.getId() == null)) return true;
        var query = new QueryWrapper<ResourceLink>().eq("type", "DISK");
        if (link != null && link.getMovieId() != null) {
            query.and(q -> q.isNull("movie_id").or().apply("BINARY movie_id <> BINARY {0}", link.getMovieId()));
        }
        query.and(q -> {
            if (link != null && link.getId() != null) {
                q.or(c -> c.in("source", BINDINGS).eq("source_ref", link.getId().toString()));
            }
            for (String id : ids) {
                q.or(c -> c.in("source", REMOTE).eq("source_ref", id).apply("BINARY source_ref = BINARY {0}", id));
            }
            for (String url : urls) {
                q.or().apply("BINARY TRIM(TRAILING '/' FROM SUBSTRING_INDEX(SUBSTRING_INDEX(url, '#', 1), '?', 1)) = BINARY {0}", url);
            }
        });
        return links.count(query) > 0;
    }

    private static void addUrl(Set<String> urls, String value) {
        if (value == null || value.isBlank()) return;
        String base = value.strip().split("[?#]", 2)[0].replaceFirst("/+$", "");
        if (!base.isBlank()) urls.add(base);
    }
}
