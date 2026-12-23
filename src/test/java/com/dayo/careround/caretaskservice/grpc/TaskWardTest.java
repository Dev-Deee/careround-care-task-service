package com.dayo.careround.caretaskservice.grpc;

import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.repositories.CareTaskRepository;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

class TaskWardTest {

    private final CareTaskRepository tasks = mock(CareTaskRepository.class);
    @SuppressWarnings("unchecked")
    private final StreamObserver<TaskWardResponse> observer = mock(StreamObserver.class);

    private void call(String id) {
        new CareTaskQueryGrpcService(tasks).getTaskWard(TaskWardRequest.newBuilder().setTaskId(id).build(), observer);
    }

    @Test
    void answersTheWardAnEmptyWardAndNotFound() {
        CareTask with = new CareTask(), without = new CareTask();
        with.setWardId(UUID.randomUUID());
        when(tasks.findByPublicId(with.getPublicId())).thenReturn(Optional.of(with));
        when(tasks.findByPublicId(without.getPublicId())).thenReturn(Optional.of(without));
        call(with.getPublicId().toString());
        verify(observer).onNext(TaskWardResponse.newBuilder().setFound(true).setWardId(with.getWardId().toString()).build());
        call(without.getPublicId().toString());
        verify(observer).onNext(TaskWardResponse.newBuilder().setFound(true).build());
        call(UUID.randomUUID().toString());
        verify(observer).onNext(TaskWardResponse.getDefaultInstance());
    }

    @Test
    void aMalformedIdIsInvalidArgument() {
        call("x");
        verify(observer).onError(argThat(t -> Status.fromThrowable(t).getCode() == Status.Code.INVALID_ARGUMENT));
    }
}
