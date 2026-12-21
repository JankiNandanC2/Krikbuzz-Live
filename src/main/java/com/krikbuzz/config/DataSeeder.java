package com.krikbuzz.config;

import com.krikbuzz.model.CricketMatch;
import com.krikbuzz.repo.MatchRepository;
import com.krikbuzz.service.AuthService;
import com.krikbuzz.service.MatchSimulatorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class DataSeeder {

    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);

    private final AuthService authService;
    private final MatchRepository matchRepository;
    private final MatchSimulatorService simulatorService;

    @Value("${krikbuzz.admin.email}") private String adminEmail;
    @Value("${krikbuzz.admin.password}") private String adminPassword;
    @Value("${krikbuzz.admin.name}") private String adminName;
    @Value("${krikbuzz.fan.email}") private String fanEmail;
    @Value("${krikbuzz.fan.password}") private String fanPassword;
    @Value("${krikbuzz.fan.name}") private String fanName;
    @Value("${krikbuzz.simulator.overs-per-innings:5}") private int oversPerInnings;

    public DataSeeder(AuthService authService,
                      MatchRepository matchRepository,
                      MatchSimulatorService simulatorService) {
        this.authService = authService;
        this.matchRepository = matchRepository;
        this.simulatorService = simulatorService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        authService.ensureSeedUser(adminEmail, adminPassword, adminName, "admin");
        authService.ensureSeedUser(fanEmail, fanPassword, fanName, "fan");

        CricketMatch demo = matchRepository.findById("demo").orElseGet(() ->
                matchRepository.save(new CricketMatch(
                        "demo",
                        "India vs Australia · 3rd T20I",
                        "India", "IND",
                        "Australia", "AUS",
                        "Wankhede Stadium, Mumbai",
                        oversPerInnings,
                        true
                ))
        );

        // Seed initial 3 balls on first boot so match centre isn't empty on frame 1
        if (demo.getLastSeq() == 0) {
            for (int i = 0; i < 3; i++) {
                simulatorService.simulateNextBall("demo", null);
            }
        }

        if (matchRepository.findById("ipl-classic").isEmpty()) {
            CricketMatch second = matchRepository.save(new CricketMatch(
                    "ipl-classic",
                    "Mumbai Stars vs Bengaluru Royals",
                    "Mumbai Stars", "MUM",
                    "Bengaluru Royals", "BLR",
                    "M. Chinnaswamy Stadium, Bengaluru",
                    5,
                    true
            ));
            if (second.getLastSeq() == 0) {
                simulatorService.simulateNextBall("ipl-classic", null);
                simulatorService.simulateNextBall("ipl-classic", null);
            }
        }

        log.info("Krikbuzz Live seeded. Demo match ready with {}+ balls. Admin: {}, Fan: {}",
                demo.getLastSeq(), adminEmail, fanEmail);
    }
}
