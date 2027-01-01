package com.gying.movie.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.gying.movie.entity.MovieMetadata;

import java.util.List;

public interface IMovieMetadataService extends IService<MovieMetadata> {
    MovieMetadata getMovieWithResources(String id);
    com.baomidou.mybatisplus.extension.plugins.pagination.Page<MovieMetadata> getResourceRankedPage(
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<MovieMetadata> page,
            com.baomidou.mybatisplus.core.conditions.Wrapper<MovieMetadata> query);
    com.baomidou.mybatisplus.extension.plugins.pagination.Page<MovieMetadata> getFeaturedPage(
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<MovieMetadata> page,
            com.baomidou.mybatisplus.core.conditions.Wrapper<MovieMetadata> query);
    List<String> getDistinctStrings(String column);
    List<String> getDistinctStrings(String column, String category);
    List<String> getDistinctYears();
    List<String> getDistinctYears(String category);
}
