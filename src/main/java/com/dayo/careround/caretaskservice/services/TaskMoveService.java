package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.dto.response.CareTaskResponse;
import com.dayo.careround.caretaskservice.exception.InvalidTaskStateException;
import com.dayo.careround.caretaskservice.grpc.ChargeVerificationClient;
import com.dayo.careround.caretaskservice.grpc.StaffDutyClient;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Asks ward-service what it has to know before a task moves, outside the transaction that moves it. */
@Service
@RequiredArgsConstructor
public class TaskMoveService {

    private final CareTaskService tasks;
    private final ChargeVerificationClient charge;
    private final StaffDutyClient duty;

    public CareTaskResponse move(UUID taskId, UUID wardId, UUID toNurse, UUID chargeNurse) {
        if (wardId == null) throw new InvalidTaskStateException("The ward of this patient could not be found just now. Try again");
        if (!charge.isActiveChargeNurse(wardId, chargeNurse)) {
            throw new AccessDeniedException("Only the ward's charge nurse may move a task");
        }
        UUID holder = tasks.holderOf(taskId);
        Set<UUID> ask = new HashSet<>(Set.of(toNurse));
        if (holder != null) ask.add(holder);
        Map<UUID, StaffDutyClient.OnDuty> onDuty = duty.onDuty(ask);
        StaffDutyClient.OnDuty target = onDuty.get(toNurse);
        if (target == null || !target.nurse() || !wardId.equals(target.wardId())) {
            throw new InvalidTaskStateException("Choose a nurse who is clocked in on this ward");
        }
        return tasks.move(taskId, holder, onDuty.containsKey(holder), toNurse, chargeNurse);
    }
}
