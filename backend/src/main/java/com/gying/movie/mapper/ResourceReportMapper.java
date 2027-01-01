package com.gying.movie.mapper;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.dto.ResourceReportAdminDTO;
import com.gying.movie.entity.ResourceReport;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ResourceReportMapper extends BaseMapper<ResourceReport> {
    @Select("""
            SELECT report.*, rl.movie_id, rl.name AS resource_name, rl.provider, rl.url, rl.link_status,
                   reporter.username AS reporter_name,
            """ + ResourceLinkMapper.LABELS + """
            FROM resource_report report
            LEFT JOIN resource_link rl ON rl.id = report.resource_id
            LEFT JOIN sys_user reporter ON reporter.id = report.user_id
            """ + ResourceLinkMapper.LABEL_JOINS + " ${ew.customSqlSegment}")
    Page<ResourceReportAdminDTO> selectWithLabels(Page<ResourceReportAdminDTO> page, @Param("ew") Wrapper<ResourceReport> filters);
}
