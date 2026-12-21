package com.krikbuzz.repo;

import com.krikbuzz.model.Prediction;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface PredictionRepository extends JpaRepository<Prediction, Long> {
    Optional<Prediction> findByMatchIdAndCycleAndInningsAndOverNumAndUserId(
        String matchId, int cycle, int innings, int overNum, Long userId);
    List<Prediction> findByMatchIdAndCycleAndInningsAndOverNumAndScoredFalse(
        String matchId, int cycle, int innings, int overNum);
    List<Prediction> findByMatchIdAndUserIdOrderByCreatedAtDesc(String matchId, Long userId);
    List<Prediction> findByMatchId(String matchId);
}
