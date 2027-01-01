package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.UserFavorite;
import com.gying.movie.mapper.MovieMetadataMapper;
import com.gying.movie.mapper.UserFavoriteMapper;
import com.gying.movie.service.IUserFavoriteService;
import java.time.LocalDateTime;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class UserFavoriteServiceImpl extends ServiceImpl<UserFavoriteMapper, UserFavorite> implements IUserFavoriteService {
    private final MovieMetadataMapper movies;

    public UserFavoriteServiceImpl(MovieMetadataMapper movies) {
        this.movies = movies;
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FavoriteState setFavorite(Long userId, String movieId, Boolean desired) {
        // Serialize changes for this film, including two simultaneous first saves. Preserve the metadata timestamp.
        MovieMetadata movie = movies.selectOne(new LambdaQueryWrapper<MovieMetadata>()
                .select(MovieMetadata::getId, MovieMetadata::getPopularity, MovieMetadata::getUpdatedAt)
                .eq(MovieMetadata::getId, movieId).last("FOR UPDATE"));
        if (movie == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found");
        UserFavorite existing = getOne(new LambdaQueryWrapper<UserFavorite>()
                .eq(UserFavorite::getUserId, userId).eq(UserFavorite::getMovieId, movie.getId()));
        // Older clients toggle. An explicit target makes a repeated save or removal idempotent.
        boolean target = desired == null ? existing == null : desired;
        if (target != (existing != null)) {
            int popularity = movie.getPopularity() == null ? 0 : movie.getPopularity();
            if (target) {
                UserFavorite favorite = new UserFavorite();
                favorite.setUserId(userId);
                favorite.setMovieId(movie.getId());
                favorite.setCreatedAt(LocalDateTime.now());
                if (!save(favorite)) throw new IllegalStateException("Favorite was not saved");
            } else if (!removeById(existing.getId())) {
                throw new IllegalStateException("Favorite was not removed");
            }
            if (target || popularity > 0) {
                movie.setPopularity(target ? Math.incrementExact(popularity) : popularity - 1);
                if (movies.updateById(movie) != 1) throw new IllegalStateException("Popularity was not saved");
            }
        }
        long count = count(new LambdaQueryWrapper<UserFavorite>().eq(UserFavorite::getMovieId, movie.getId()));
        return new FavoriteState(target, count);
    }
}
