package com.universe.media.application.ports;

import com.universe.media.domain.MediaWorkerNode;

import java.util.List;
import java.util.Optional;

public interface MediaWorkerNodeRepositoryPort {

    MediaWorkerNode upsert(MediaWorkerNode node);

    Optional<MediaWorkerNode> findByWorkerId(String workerId);

    List<MediaWorkerNode> findAllOrderedByHeartbeatDesc();
}
