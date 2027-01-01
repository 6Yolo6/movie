package com.gying.movie.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.IService;
import com.gying.movie.dto.ResourceAdminDTO;
import com.gying.movie.entity.ResourceLink;
import java.util.List;

public interface IResourceLinkService extends IService<ResourceLink> {
    Page<ResourceAdminDTO> pageWithLabels(int page, int size, QueryWrapper<ResourceLink> filters);

    List<ResourceLink> getResourcesByMovieId(String movieId);

    void addResource(ResourceLink resourceLink);
}
