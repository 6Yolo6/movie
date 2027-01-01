package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.gying.movie.dto.ResourceReportAdminDTO;
import com.gying.movie.entity.ResourceReport;
import com.gying.movie.mapper.ResourceReportMapper;
import com.gying.movie.service.IResourceReportService;
import org.springframework.stereotype.Service;

@Service
public class ResourceReportServiceImpl extends ServiceImpl<ResourceReportMapper, ResourceReport>
        implements IResourceReportService {

    @Override
    public Page<ResourceReportAdminDTO> pageWithLabels(int page, int size, QueryWrapper<ResourceReport> filters) {
        filters.orderByDesc("report.created_at", "report.id");
        return baseMapper.selectWithLabels(new Page<>(Math.max(page, 1), Math.min(Math.max(size, 1), 100)), filters);
    }
}
