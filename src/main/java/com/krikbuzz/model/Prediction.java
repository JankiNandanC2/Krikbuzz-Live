package com.krikbuzz.model;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "predictions", uniqueConstraints = {
    @UniqueConstraint(name = "uk_pred_match_cycle_inn_over_user",
                      columnNames = {"matchId", "cycle", "innings", "overNum", "userId"})
})
public class Prediction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String matchId;

    @Column(nullable = false)
    private int cycle;

    @Column(nullable = false)
    private int innings;

    @Column(nullable = false)
    private int overNum;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false, length = 80)
    private String userName;

    @Column(nullable = false, length = 10)
    private String bucket; // "0-5", "6-10", "11+"

    private Integer actualRuns;

    @Column(length = 10)
    private String actualBucket;

    @Column(nullable = false)
    private int pointsAwarded = 0;

    @Column(nullable = false)
    private boolean scored = false;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    public Prediction() {}

    public Long getId() { return id; }
    public String getMatchId() { return matchId; }
    public void setMatchId(String matchId) { this.matchId = matchId; }
    public int getCycle() { return cycle; }
    public void setCycle(int cycle) { this.cycle = cycle; }
    public int getInnings() { return innings; }
    public void setInnings(int innings) { this.innings = innings; }
    public int getOverNum() { return overNum; }
    public void setOverNum(int overNum) { this.overNum = overNum; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getUserName() { return userName; }
    public void setUserName(String userName) { this.userName = userName; }
    public String getBucket() { return bucket; }
    public void setBucket(String bucket) { this.bucket = bucket; }
    public Integer getActualRuns() { return actualRuns; }
    public void setActualRuns(Integer actualRuns) { this.actualRuns = actualRuns; }
    public String getActualBucket() { return actualBucket; }
    public void setActualBucket(String actualBucket) { this.actualBucket = actualBucket; }
    public int getPointsAwarded() { return pointsAwarded; }
    public void setPointsAwarded(int pointsAwarded) { this.pointsAwarded = pointsAwarded; }
    public boolean isScored() { return scored; }
    public void setScored(boolean scored) { this.scored = scored; }
    public Instant getCreatedAt() { return createdAt; }
}
