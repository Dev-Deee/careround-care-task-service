package com.dayo.careround.caretaskservice.grpc;

import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import com.dayo.careround.caretaskservice.data.repositories.CareTaskRepository;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import net.devh.boot.grpc.server.service.GrpcService;

import java.util.List;
import java.util.UUID;

@GrpcService
@RequiredArgsConstructor
public class CareTaskQueryGrpcService extends CareTaskQueryServiceGrpc.CareTaskQueryServiceImplBase {

    private final CareTaskRepository careTaskRepository;

    @Override
    public void getPendingTaskIds(PendingTaskIdsRequest request, StreamObserver<PendingTaskIdsResponse> responseObserver) {
        UUID patientId = UUID.fromString(request.getPatientId());

        List<String> pendingTaskIds = careTaskRepository
                .findByPatientIdAndStatusIn(patientId, List.of(CareTaskStatus.PENDING, CareTaskStatus.IN_PROGRESS, CareTaskStatus.OVERDUE)) // still owed
                .stream()
                .map(CareTask::getPublicId)
                .map(UUID::toString)
                .toList();

        PendingTaskIdsResponse response = PendingTaskIdsResponse.newBuilder()
                .addAllTaskIds(pendingTaskIds)
                .build();

        responseObserver.onNext(response);
        responseObserver.onCompleted();
    }

    @Override
    public void getTaskWard(TaskWardRequest request, StreamObserver<TaskWardResponse> responseObserver) {
        UUID taskId;
        try {
            taskId = UUID.fromString(request.getTaskId());
        } catch (IllegalArgumentException e) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("task_id must be a UUID").asRuntimeException());
            return;
        }
        TaskWardResponse.Builder reply = TaskWardResponse.newBuilder();
        careTaskRepository.findByPublicId(taskId).ifPresent(task -> {
            reply.setFound(true);
            if (task.getWardId() != null) reply.setWardId(task.getWardId().toString());
        });
        responseObserver.onNext(reply.build());
        responseObserver.onCompleted();
    }
}
