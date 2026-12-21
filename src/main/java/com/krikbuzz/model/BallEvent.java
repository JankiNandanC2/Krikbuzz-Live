package com.krikbuzz.model;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "ball_events", uniqueConstraints = {
    @UniqueConstraint(name = "uk_ball_match_seq", columnNames = {"matchId", "seq"})
}, indexes = {
    @Index(name = "idx_ball_match_cycle_inn", columnList = "matchId,cycle,innings,seq")
})
public class BallEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String matchId;

    @Column(nullable = false)
    private int seq;

    @Column(nullable = false)
    private int cycle;

    @Column(nullable = false)
    private int innings; // 1 or 2

    @Column(nullable = false)
    private int overNum; // 1-indexed (e.g., over 1 = balls 0.1..0.6)

    @Column(nullable = false)
    private int ballInOver; // 1..6 legal ball index

    @Column(nullable = false)
    private boolean legal;

    @Column(nullable = false)
    private int runsBatter;

    @Column(nullable = false)
    private int runsExtras;

    @Column(nullable = false)
    private int totalRuns;

    @Column(nullable = false, length = 10)
    private String extraType; // NONE, WD, NB, LB, B

    @Column(nullable = false)
    private boolean wicket;

    @Column(length = 40)
    private String wicketType;

    @Column(nullable = false, length = 80)
    private String batter;

    @Column(nullable = false, length = 80)
    private String bowler;

    @Column(nullable = false, length = 500)
    private String commentary;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    public BallEvent() {}

    public Long getId() { return id; }
    public String getMatchId() { return matchId; }
    public void setMatchId(String matchId) { this.matchId = matchId; }
    public int getSeq() { return seq; }
    public void setSeq(int seq) { this.seq = seq; }
    public int getCycle() { return cycle; }
    public void setCycle(int cycle) { this.cycle = cycle; }
    public int getInnings() { return innings; }
    public void setInnings(int innings) { this.innings = innings; }
    public int getOverNum() { return overNum; }
    public void setOverNum(int overNum) { this.overNum = overNum; }
    public int getBallInOver() { return ballInOver; }
    public void setBallInOver(int ballInOver) { this.ballInOver = ballInOver; }
    public boolean isLegal() { return legal; }
    public void setLegal(boolean legal) { this.legal = legal; }
    public int getRunsBatter() { return runsBatter; }
    public void setRunsBatter(int runsBatter) { this.runsBatter = runsBatter; }
    public int getRunsExtras() { return runsExtras; }
    public void setRunsExtras(int runsExtras) { this.runsExtras = runsExtras; }
    public int getTotalRuns() { return totalRuns; }
    public void setTotalRuns(int totalRuns) { this.totalRuns = totalRuns; }
    public String getExtraType() { return extraType; }
    public void setExtraType(String extraType) { this.extraType = extraType; }
    public boolean isWicket() { return wicket; }
    public void setWicket(boolean wicket) { this.wicket = wicket; }
    public String getWicketType() { return wicketType; }
    public void setWicketType(String wicketType) { this.wicketType = wicketType; }
    public String getBatter() { return batter; }
    public void setBatter(String batter) { this.batter = batter; }
    public String getBowler() { return bowler; }
    public void setBowler(String bowler) { this.bowler = bowler; }
    public String getCommentary() { return commentary; }
    public void setCommentary(String commentary) { this.commentary = commentary; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public String getOverLabel() {
        if (ballInOver >= 6 && legal) {
            return overNum + ".0";
        }
        return (overNum - 1) + "." + ballInOver;
    }

    public String getShortBadge() {
        if (wicket) return "W";
        if ("WD".equals(extraType)) return totalRuns > 1 ? totalRuns + "WD" : "WD";
        if ("NB".equals(extraType)) return totalRuns > 1 ? totalRuns + "NB" : "NB";
        return String.valueOf(totalRuns);
    }
}
