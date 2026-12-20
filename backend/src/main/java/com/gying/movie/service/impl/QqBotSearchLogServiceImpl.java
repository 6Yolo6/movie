package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.gying.movie.entity.QqBotSearchLog;
import com.gying.movie.mapper.QqBotSearchLogMapper;
import com.gying.movie.service.IQqBotSearchLogService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class QqBotSearchLogServiceImpl extends ServiceImpl<QqBotSearchLogMapper, QqBotSearchLog>
        implements IQqBotSearchLogService {
    private TransferFailureReviewService failureReview;

    @Autowired(required = false)
    public void configureFailureReview(TransferFailureReviewService review) {
        this.failureReview = review;
    }

    @Override
    public boolean save(QqBotSearchLog entity) {
        boolean saved = super.save(entity);
        if (saved) captureFailure(entity);
        return saved;
    }

    @Override
    public boolean updateById(QqBotSearchLog entity) {
        boolean updated = super.updateById(entity);
        if (updated) captureFailure(entity);
        return updated;
    }

    private void captureFailure(QqBotSearchLog entity) {
        if (entity != null && TransferFailureCapture.eligible(entity.getStatus(), entity.getFailureReason())) {
            TransferFailureCapture.afterWrite(failureReview, TransferFailureCapture.snapshot(
                    "QQ_SEARCH", entity.getId(), entity.getMovieId(), entity.getStatus(), entity.getFailureReason(),
                    TransferFailureCapture.time(entity.getCreatedAt()),
                    null, null, null, null, null));
        }
    }
}
