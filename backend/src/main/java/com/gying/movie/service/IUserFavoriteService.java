package com.gying.movie.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.gying.movie.entity.UserFavorite;

public interface IUserFavoriteService extends IService<UserFavorite> {
    record FavoriteState(boolean favorited, long count) { }

    FavoriteState setFavorite(Long userId, String movieId, Boolean desired);
}
