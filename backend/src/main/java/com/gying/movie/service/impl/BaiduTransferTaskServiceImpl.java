package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.gying.movie.entity.BaiduTransferTask;
import com.gying.movie.mapper.BaiduTransferTaskMapper;
import com.gying.movie.service.IBaiduTransferTaskService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class BaiduTransferTaskServiceImpl extends ServiceImpl<BaiduTransferTaskMapper, BaiduTransferTask>
        implements IBaiduTransferTaskService {
    private TransferFailureReviewService failureReview;

    @Autowired(required = false)
    public void configureFailureReview(TransferFailureReviewService review) {
        this.failureReview = review;
    }

    @Override
    public boolean save(BaiduTransferTask entity) {
        boolean saved = super.save(entity);
        if (saved) captureFailure(entity);
        return saved;
    }

    @Override
    public boolean updateById(BaiduTransferTask entity) {
        boolean updated = super.updateById(entity);
        if (updated) captureFailure(entity);
        return updated;
    }

    private void captureFailure(BaiduTransferTask entity) {
        if (entity != null && TransferFailureCapture.eligible(entity.getStatus(), entity.getLastError())) {
            TransferFailureCapture.afterWrite(failureReview, TransferFailureCapture.snapshot(
                    "BAIDU_TASK", entity.getId(), entity.getMovieId(), entity.getStatus(), entity.getLastError(),
                    TransferFailureCapture.time(entity.getUpdatedAt(), entity.getFinishedAt(), entity.getCreatedAt()),
                    entity.getAttempts(), entity.getRequestPayload(), entity.getPhase(), entity.getDiscoveryResultId(), null));
        }
    }
}
