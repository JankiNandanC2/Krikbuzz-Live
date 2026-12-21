package com.krikbuzz.repo;

import com.krikbuzz.model.BallEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface BallEventRepository extends JpaRepository<BallEvent, Long> {
    List<BallEvent> findByMatchIdAndSeqGreaterThanOrderBySeqAsc(String matchId, int seq);
    List<BallEvent> findByMatchIdAndCycleOrderBySeqAsc(String matchId, int cycle);
    List<BallEvent> findByMatchIdAndCycleAndInningsOrderBySeqAsc(String matchId, int cycle, int innings);
    List<BallEvent> findByMatchIdAndCycleAndInningsAndOverNumOrderBySeqAsc(String matchId, int cycle, int innings, int overNum);
    Optional<BallEvent> findTopByMatchIdOrderBySeqDesc(String matchId);
    Optional<BallEvent> findByMatchIdAndSeq(String matchId, int seq);
}
