package com.gying.movie.dto;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

public record MovieHomeDTO(Page<MovieCardDTO> recentHot, Page<MovieCardDTO> mv,
                           Page<MovieCardDTO> tv, Page<MovieCardDTO> ac) { }
