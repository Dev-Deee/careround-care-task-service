package com.dayo.careround.caretaskservice.grpc;

import com.dayo.careround.caretaskservice.exception.DownstreamServiceUnavailableException;
import com.dayo.careround.wardservice.grpc.Duty;
import com.dayo.careround.wardservice.grpc.GetDutyRequest;
import com.dayo.careround.wardservice.grpc.StaffDutyServiceGrpc;
import io.grpc.StatusRuntimeException;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
public class StaffDutyClient {

    @GrpcClient("ward-service")
    private StaffDutyServiceGrpc.StaffDutyServiceBlockingStub dutyStub;

    @Value("${app.grpc.deadline-ms:5000}")
    private long deadlineMs;

    public record OnDuty(UUID wardId, boolean nurse) {}

    /** The ones who are clocked in. 503 if ward-service does not answer: nobody is taken for gone home by mistake. */
    public Map<UUID, OnDuty> onDuty(Collection<UUID> staffIds) {
        try {
            return dutyStub.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS)
                    .getDuty(GetDutyRequest.newBuilder().addAllStaffIds(staffIds.stream().map(UUID::toString).toList()).build())
                    .getOnDutyList().stream()
                    .collect(Collectors.toMap(d -> UUID.fromString(d.getStaffId()), StaffDutyClient::duty, (a, b) -> a));
        } catch (StatusRuntimeException e) {
            throw new DownstreamServiceUnavailableException("Could not check who is on duty (ward-service: " + e.getStatus().getCode() + ")", e);
        }
    }

    private static OnDuty duty(Duty d) {
        return new OnDuty(UUID.fromString(d.getWardId()), "NURSE".equals(d.getRole()));
    }
}
