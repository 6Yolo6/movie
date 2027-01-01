package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.mapper.MovieMetadataMapper;
import com.gying.movie.service.IMovieMetadataService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

@Service
public class MovieMetadataServiceImpl extends ServiceImpl<MovieMetadataMapper, MovieMetadata>
        implements IMovieMetadataService {

    @Autowired
    private MovieMetadataMapper movieMetadataMapper;

    @Autowired(required = false)
    private MovieMergeAliasResolver mergeAliases;

    @Override
    public MovieMetadata getById(java.io.Serializable id) {
        return super.getById(mergeAliases == null ? id : mergeAliases.resolve(String.valueOf(id)));
    }

    @Override
    public MovieMetadata getMovieWithResources(String id) {
        return this.getById(id);
    }

    @Override
    public com.baomidou.mybatisplus.extension.plugins.pagination.Page<MovieMetadata> getResourceRankedPage(
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<MovieMetadata> page,
            com.baomidou.mybatisplus.core.conditions.Wrapper<MovieMetadata> query) {
        return movieMetadataMapper.selectResourceRankedPage(page, query);
    }

    @Override
    public com.baomidou.mybatisplus.extension.plugins.pagination.Page<MovieMetadata> getFeaturedPage(
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<MovieMetadata> page,
            com.baomidou.mybatisplus.core.conditions.Wrapper<MovieMetadata> query) {
        return movieMetadataMapper.selectFeaturedPage(page, query);
    }

    @Override
    public List<String> getDistinctStrings(String column) {
        return getDistinctStrings(column, null);
    }

    @Override
    public List<String> getDistinctStrings(String column, String category) {
        Set<String> allowedColumns = Set.of("genres", "regions", "languages");
        if (!allowedColumns.contains(column)) {
            throw new IllegalArgumentException("Unsupported filter column: " + column);
        }
        return movieMetadataMapper.selectDistinctJsonValues(column, category);
    }

    @Override
    public List<String> getDistinctYears() {
        return getDistinctYears(null);
    }

    @Override
    public List<String> getDistinctYears(String category) {
        return movieMetadataMapper.selectDistinctYears(category);
    }
}
