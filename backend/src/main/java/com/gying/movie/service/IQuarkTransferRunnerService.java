package com.gying.movie.service;

import com.gying.movie.dto.QuarkTransferRunResult;

public interface IQuarkTransferRunnerService {
    QuarkTransferRunResult submitPending(int limit);

    QuarkTransferRunResult submitOne(Long taskId);

    /** Process the selected task only. A failure must not enqueue a replacement discovery. */
    QuarkTransferRunResult submitSelected(Long taskId);
}
