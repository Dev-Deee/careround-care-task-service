package com.dayo.careround.caretaskservice.data.repositories;

import com.dayo.careround.caretaskservice.data.models.CareTaskMove;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface CareTaskMoveRepository extends JpaRepository<CareTaskMove, UUID> {}
