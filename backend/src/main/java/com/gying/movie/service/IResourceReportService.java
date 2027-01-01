package com.gying.movie.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.IService;
import com.gying.movie.dto.ResourceReportAdminDTO;
import com.gying.movie.entity.ResourceReport;

public interface IResourceReportService extends IService<ResourceReport> {
    Page<ResourceReportAdminDTO> pageWithLabels(int page, int size, QueryWrapper<ResourceReport> filters);
}
