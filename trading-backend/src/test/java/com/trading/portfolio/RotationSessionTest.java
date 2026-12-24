package com.trading.portfolio;

import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static com.trading.portfolio.RotationSession.*;
import static org.junit.jupiter.api.Assertions.*;

class RotationSessionTest {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final Instant OPEN = LocalDate.of(2026,12,24).atTime(9,30).atZone(ET).toInstant();

    private static Minute bar(Instant open, int minute, String symbol) {
        double step = symbol.equals("TEST") ? 0.01 : 0;
        double price = 100 + step*minute;
        return new Minute(open.plusSeconds(60L*minute),price,price+1,price-1,price+step,10);
    }

    private static Optional<Coverage> poll(RotationSession s, Instant open, int minute, int skip) {
        var at = open.plusSeconds(60L*minute+50);
        return s.sample(at,open.plusSeconds(210*60),"TEST",name ->
                name.equals("TEST") && minute==skip ? Optional.empty()
                        : Optional.of(bar(open,minute-1,name)));
    }

    @Test void earlyCloseAndWeekendDoNotReadCache() {
        var s = new RotationSession();
        var bell = OPEN.plusSeconds(210*60);
        for (var now : List.of(OPEN.minusSeconds(1),bell,bell.plusSeconds(60),OPEN.plusSeconds(86400)))
            assertTrue(s.sample(now,bell,"TEST",name -> {throw new AssertionError();}).isEmpty());
        var saturday = OPEN.plus(Duration.ofDays(2));
        assertTrue(s.sample(saturday,saturday.plusSeconds(210*60),"TEST",name -> {throw new AssertionError();}).isEmpty());
        for (int i=1;i<210;i++) {
            var result = poll(s,OPEN,i,-1);
            assertEquals(i%5==0,result.isPresent());
            assertTrue(poll(s,OPEN,i,-1).isEmpty());
            if (i==30) {
                assertEquals(1,result.orElseThrow().positiveExcess());
                assertEquals(0,result.orElseThrow().estimates());
            }
            if (i==55) assertEquals(1,result.orElseThrow().matured());
        }
    }

    @Test void noImputationOrLearningFromCurrentSession() {
        var s = new RotationSession();
        for (int i=1;i<=70;i++) {
            var result = poll(s,OPEN,i,40);
            if (i==55) {
                assertEquals(1,result.orElseThrow().missingOutcomes());
                assertEquals(0,result.orElseThrow().complete());
            }
            if (i==70) {
                assertEquals(1,result.orElseThrow().complete());
                assertEquals(0,result.orElseThrow().estimates());
            }
        }
    }

    @Test void rejectsRevisionsAndDoesNotReadFormingMinutesOrMixSessions() {
        var s = new RotationSession();
        for (int i=1;i<30;i++) poll(s,OPEN,i,-1);
        var edited = bar(OPEN,28,"TEST");
        s.sample(OPEN.plusSeconds(29*60+55),OPEN.plusSeconds(210*60),"TEST",
                name -> name.equals("TEST") ? Optional.of(new Minute(edited.start(),100,101,99,100,2))
                        : Optional.empty());
        var invalid = poll(s,OPEN,30,-1).orElseThrow();
        assertEquals(1,invalid.conflicts());
        assertEquals(0,invalid.complete());
        var monday = OPEN.plus(Duration.ofDays(4));
        var next = poll(s,monday,30,-1).orElseThrow();
        assertEquals(0,next.complete());
        assertEquals(0,next.conflicts());
        var forming = new RotationSession();
        for (int i=1;i<30;i++) poll(forming,OPEN,i,-1);
        assertEquals(0,forming.sample(OPEN.plusSeconds(30*60+50),OPEN.plusSeconds(210*60),
                "TEST",name -> Optional.of(bar(OPEN,30,name))).orElseThrow().complete());
    }

    @Test void twentyDistinctPriorDaysRequiredAndRestartAbstains() {
        var study = new RotationSession();
        var day = OPEN.atZone(ET);
        for (int n=0;n<=20;n++) {
            while (day.getDayOfWeek().getValue()>5) day=day.plusDays(1);
            var open = day.toInstant();
            for (int i=1;i<=100;i++) {
                var sample = poll(study,open,i,-1);
                if (i==30) assertEquals(n==20 ? 3 : 0,sample.orElseThrow().estimates());
                if (i==55) assertEquals(n==20 ? 1 : 0,sample.orElseThrow().scored());
            }
            day=day.plusDays(1);
        }
        var restarted = new RotationSession();
        for (int i=1;i<=30;i++) {
            var sample = poll(restarted,OPEN,i,-1);
            if (i==30) assertEquals(0,sample.orElseThrow().estimates());
        }
    }
}
