package com.gying.movie.mapper;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.dto.ResourceAdminDTO;
import com.gying.movie.entity.ResourceLink;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ResourceLinkMapper extends BaseMapper<ResourceLink> {
    String LABELS = """
            movie.title_cn AS movie_title,
            CASE WHEN uploader.nickname REGEXP '[^[:space:]]' THEN uploader.nickname
                 ELSE uploader.username END AS uploader_name
            """;
    String LABEL_JOINS = """
            LEFT JOIN movie_metadata movie ON movie.id = rl.movie_id
            LEFT JOIN sys_user uploader ON uploader.id = rl.uploader_id
            """;

    @Select("SELECT rl.*, " + LABELS + " FROM resource_link rl " + LABEL_JOINS + " ${ew.customSqlSegment}")
    Page<ResourceAdminDTO> selectWithLabels(Page<ResourceAdminDTO> page, @Param("ew") Wrapper<ResourceLink> filters);
}
