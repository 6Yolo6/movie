package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.gying.movie.entity.ResourceDiscoveryResult;
import com.gying.movie.mapper.ResourceDiscoveryResultMapper;
import com.gying.movie.service.IResourceDiscoveryResultService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class ResourceDiscoveryResultServiceImpl extends ServiceImpl<ResourceDiscoveryResultMapper, ResourceDiscoveryResult>
        implements IResourceDiscoveryResultService {
    private TransferFailureReviewService failureReview;

    @Autowired(required = false)
    public void configureFailureReview(TransferFailureReviewService review) {
        this.failureReview = review;
    }

    @Override
    public boolean save(ResourceDiscoveryResult entity) {
        boolean saved = super.save(entity);
        if (saved) captureFailure(entity);
        return saved;
    }

    @Override
    public boolean updateById(ResourceDiscoveryResult entity) {
        boolean updated = super.updateById(entity);
        if (updated) captureFailure(entity);
        return updated;
    }

    private void captureFailure(ResourceDiscoveryResult entity) {
        if (entity != null && TransferFailureCapture.eligible(entity.getStatus(), entity.getFailureReason())) {
            TransferFailureCapture.afterWrite(failureReview, TransferFailureCapture.snapshot(
                    "DISCOVERY", entity.getId(), entity.getMovieId(), entity.getStatus(), entity.getFailureReason(),
                    TransferFailureCapture.time(entity.getUpdatedAt(), entity.getCreatedAt()),
                    null, null, null, entity.getId(), entity.getResourceLinkId()));
        }
    }
}
