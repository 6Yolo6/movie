package com.gying.movie.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.ResourceReport;
import org.springframework.util.StringUtils;

/** Shared filters for the resource and report joins. Keep every keyword alternative inside one AND group. */
public record ResourceListFilter(String linkStatus, String provider, String keyword) {
    public QueryWrapper<ResourceLink> mine(Long uploaderId, Integer auditStatus, String movieId) {
        return resources(auditStatus, movieId, null, false).eq("rl.uploader_id", uploaderId);
    }

    public QueryWrapper<ResourceLink> resources(Integer auditStatus, String movieId, String type, boolean includeDeleted) {
        QueryWrapper<ResourceLink> query = new QueryWrapper<ResourceLink>()
                .eq(!includeDeleted, "rl.status", "ACTIVE")
                .eq(auditStatus != null, "rl.audit_status", auditStatus)
                .eq(StringUtils.hasText(movieId), "rl.movie_id", movieId)
                .eq(StringUtils.hasText(type), "rl.type", type);
        return apply(query, false);
    }

    public QueryWrapper<ResourceReport> reports(String status) {
        QueryWrapper<ResourceReport> query = new QueryWrapper<ResourceReport>()
                .eq(StringUtils.hasText(status), "report.status", status);
        return apply(query, true);
    }

    private <T> QueryWrapper<T> apply(QueryWrapper<T> query, boolean reports) {
        query.eq(StringUtils.hasText(linkStatus), "rl.link_status", linkStatus)
                .eq(StringUtils.hasText(provider), "rl.provider", provider);
        if (!StringUtils.hasText(keyword)) return query;
        String term = keyword.trim();
        return query.and(match -> {
            match.like("rl.movie_id", term).or().like("rl.name", term)
                    .or().like("rl.provider", term).or().like("rl.url", term)
                    .or().like("movie.title_cn", term).or().like("movie.title_en", term)
                    .or().like("uploader.username", term).or().like("uploader.nickname", term);
            if (reports) {
                match.or().like("reporter.username", term).or().like("reporter.nickname", term);
            }
        });
    }
}
