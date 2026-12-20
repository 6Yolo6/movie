package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.gying.movie.entity.XunleiTransferTask;
import com.gying.movie.mapper.XunleiTransferTaskMapper;
import com.gying.movie.service.IXunleiTransferTaskService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class XunleiTransferTaskServiceImpl extends ServiceImpl<XunleiTransferTaskMapper, XunleiTransferTask>
        implements IXunleiTransferTaskService {
    private TransferFailureReviewService failureReview;

    @Autowired(required = false)
    public void configureFailureReview(TransferFailureReviewService review) {
        this.failureReview = review;
    }

    @Override
    public boolean save(XunleiTransferTask entity) {
        boolean saved = super.save(entity);
        if (saved) captureFailure(entity);
        return saved;
    }

    @Override
    public boolean updateById(XunleiTransferTask entity) {
        boolean updated = super.updateById(entity);
        if (updated) captureFailure(entity);
        return updated;
    }

    private void captureFailure(XunleiTransferTask entity) {
        if (entity != null && TransferFailureCapture.eligible(entity.getStatus(), entity.getLastError())) {
            TransferFailureCapture.afterWrite(failureReview, TransferFailureCapture.snapshot(
                    "XUNLEI_TASK", entity.getId(), entity.getMovieId(), entity.getStatus(), entity.getLastError(),
                    TransferFailureCapture.time(entity.getUpdatedAt(), entity.getFinishedAt(), entity.getCreatedAt()),
                    entity.getAttempts(), entity.getRequestPayload(), null, entity.getDiscoveryResultId(), null));
        }
    }
}
