package com.krikbuzz.model;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "matches")
public class CricketMatch {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 160)
    private String title;

    @Column(nullable = false, length = 80)
    private String teamA;

    @Column(nullable = false, length = 80)
    private String teamB;

    @Column(nullable = false, length = 40)
    private String teamAShort;

    @Column(nullable = false, length = 40)
    private String teamBShort;

    @Column(nullable = false, length = 120)
    private String venue;

    @Column(nullable = false, length = 20)
    private String status; // LIVE, COMPLETED

    @Column(nullable = false)
    private int oversPerInnings = 5;

    @Column(nullable = false)
    private int currentCycle = 1;

    @Column(nullable = false)
    private int currentInnings = 1;

    private Integer targetRuns;

    @Column(nullable = false)
    private int lastSeq = 0;

    @Column(length = 1200)
    private String innings1Summary;

    @Column(length = 1200)
    private String innings2Summary;

    @Column(nullable = false)
    private boolean autoLoop = true;

    @Column(nullable = false)
    private Instant updatedAt = Instant.now();

    public CricketMatch() {}

    public CricketMatch(String id, String title, String teamA, String teamAShort,
                        String teamB, String teamBShort, String venue,
                        int oversPerInnings, boolean autoLoop) {
        this.id = id;
        this.title = title;
        this.teamA = teamA;
        this.teamAShort = teamAShort;
        this.teamB = teamB;
        this.teamBShort = teamBShort;
        this.venue = venue;
        this.status = "LIVE";
        this.oversPerInnings = oversPerInnings;
        this.autoLoop = autoLoop;
        this.currentCycle = 1;
        this.currentInnings = 1;
        this.lastSeq = 0;
        this.updatedAt = Instant.now();
    }

    public String getId() { return id; }
    public String getTitle() { return title; }
    public String getTeamA() { return teamA; }
    public String getTeamB() { return teamB; }
    public String getTeamAShort() { return teamAShort; }
    public String getTeamBShort() { return teamBShort; }
    public String getVenue() { return venue; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public int getOversPerInnings() { return oversPerInnings; }
    public int getCurrentCycle() { return currentCycle; }
    public void setCurrentCycle(int currentCycle) { this.currentCycle = currentCycle; }
    public int getCurrentInnings() { return currentInnings; }
    public void setCurrentInnings(int currentInnings) { this.currentInnings = currentInnings; }
    public Integer getTargetRuns() { return targetRuns; }
    public void setTargetRuns(Integer targetRuns) { this.targetRuns = targetRuns; }
    public int getLastSeq() { return lastSeq; }
    public void setLastSeq(int lastSeq) { this.lastSeq = lastSeq; }
    public String getInnings1Summary() { return innings1Summary; }
    public void setInnings1Summary(String innings1Summary) { this.innings1Summary = innings1Summary; }
    public String getInnings2Summary() { return innings2Summary; }
    public void setInnings2Summary(String innings2Summary) { this.innings2Summary = innings2Summary; }
    public boolean isAutoLoop() { return autoLoop; }
    public void setAutoLoop(boolean autoLoop) { this.autoLoop = autoLoop; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
