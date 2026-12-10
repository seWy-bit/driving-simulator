package ru.mirea.simulator.test;

import ru.mirea.simulator.algorithm.BoundaryChecker;
import ru.mirea.simulator.algorithm.SdlpCalculator;
import ru.mirea.simulator.db.DatabaseConfig;
import ru.mirea.simulator.db.JdbcSimulatorRepository;
import ru.mirea.simulator.filter.MovingAverageFilter;
import ru.mirea.simulator.model.DrivingSession;
import ru.mirea.simulator.model.SessionSummary;
import ru.mirea.simulator.model.SessionViolation;
import ru.mirea.simulator.model.TelemetryPoint;
import ru.mirea.simulator.rule.PenaltyRule;
import ru.mirea.simulator.service.SessionEvaluator;

import java.sql.SQLException;
import java.util.*;

/**
 * Автоматизированный комплекс интеграционного, граничного и негативного тестирования (КТ4).
 * Выполняет проверку взаимодействия Java-приложения с СУБД PostgreSQL и обоих алгоритмов КТ2/КТ3.
 */
public class SimulatorDbTestSuite {
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        System.out.println("=== ЗАПУСК АВТОМАТИЗИРОВАННОГО НАБОРА ТЕСТОВ (КТ4: JAVA + POSTGRESQL) ===");

        try {
            DatabaseConfig config = DatabaseConfig.load();
            JdbcSimulatorRepository repo = new JdbcSimulatorRepository(config);
            List<PenaltyRule> rules = repo.loadPenaltyRules();
            SessionEvaluator evaluator = new SessionEvaluator(
                    new MovingAverageFilter(),
                    new SdlpCalculator(),
                    new BoundaryChecker(),
                    rules
            );

            runTest("T-01", "Позитивный: чистый заезд № 3002 (0 нарушений -> СДАНО)",
                    () -> testCleanSession3002(repo, evaluator));

            runTest("T-02", "Позитивный эталонный: заезд № 3001 (совпадение с КТ2/КТ3: SDLP=0.4826, 5 б. -> НЕ СДАНО)",
                    () -> testReferenceSession3001(repo, evaluator));

            runTest("T-03", "Интеграционный: проверка сохранения нарушений № 3001 после нового подключения к БД",
                    () -> testPersistenceAfterReconnect(config));

            runTest("T-04", "Граничный: пустой заезд № 3003 (0 точек телеметрии, защита от деления на ноль)",
                    () -> testEmptySession3003(repo, evaluator));

            runTest("T-05", "Граничный: допустимый лимит штрафов на заезде № 3004 (3 балла < 5 -> СДАНО)",
                    () -> testPenaltyThreshold3004(repo, evaluator));

            runTest("T-06", "Граничный: точное равенство порогу SDLP = 0.4000 м на заезде № 3005 (правило 2.1 не срабатывает)",
                    () -> testExactSdlpBoundary3005(repo, evaluator));

            runTest("T-07", "Негативный: запрос несуществующего заезда session_id = 9999",
                    () -> testMissingSession9999(repo));

            runTest("T-08", "Негативный (бизнес-правило): регистрация курсанта кат. D к инструктору без допуска D",
                    () -> testCategoryMismatchRollback(repo));

            runTest("T-09", "Негативный + транзакция: откат при нарушении CHECK (speed_kmh = -15.0) в телеметрии",
                    () -> testTransactionRollbackOnCheckConstraint(repo));

        } catch (Exception ex) {
            System.err.println("[FATAL] Ошибка инициализации тестовой среды: " + ex.getMessage());
            ex.printStackTrace();
            System.exit(2);
        }

        System.out.println("=========================================================================");
        System.out.printf("ИТОГО ТЕСТОВ: %d | ПРОЙДЕНО: %d | ПРОВАЛЕНО: %d%n",
                passed + failed, passed, failed);
        System.out.println("=========================================================================");

        if (failed > 0) {
            System.exit(1);
        }
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void runTest(String id, String title, ThrowingRunnable testBody) {
        System.out.println("\n[" + id + "] " + title);
        try {
            testBody.run();
            passed++;
            System.out.println("  -> СТАТУС: PASS");
        } catch (Throwable ex) {
            failed++;
            System.out.println("  -> СТАТУС: FAIL (" + ex.getMessage() + ")");
            ex.printStackTrace(System.out);
        }
    }

    private static void testCleanSession3002(JdbcSimulatorRepository repo, SessionEvaluator evaluator) throws Exception {
        DrivingSession session = repo.loadSession(3002)
                .orElseThrow(() -> new AssertionError("Заезд 3002 отсутствует в БД"));
        SessionSummary summary = evaluator.evaluate(session, 3, 0.40);
        repo.saveSessionViolations(3002, summary.getViolations());

        assertTrue(summary.isPassed(), "Ожидался статус СДАНО");
        assertEquals(0, summary.getTotalPenaltyPoints(), "Ожидалось 0 штрафных баллов");
        assertEquals(0, repo.countViolationsForSession(3002), "В таблице session_violation должно быть 0 записей");
        System.out.printf(Locale.US, "  Факт: SDLP=%.4f м, баллов=%d, записей в БД=%d%n",
                summary.getSdlpMetric(), summary.getTotalPenaltyPoints(), repo.countViolationsForSession(3002));
    }

    private static void testReferenceSession3001(JdbcSimulatorRepository repo, SessionEvaluator evaluator) throws Exception {
        DrivingSession session = repo.loadSession(3001)
                .orElseThrow(() -> new AssertionError("Заезд 3001 отсутствует в БД"));
        SessionSummary summary = evaluator.evaluate(session, 3, 0.40);
        repo.saveSessionViolations(3001, summary.getViolations());

        assertClose(0.4826, summary.getSdlpMetric(), 1e-4, "SDLP должен совпадать с КТ2/КТ3 (0.4826)");
        assertClose(-0.1813, summary.getMeanDeviation(), 1e-4, "Mean deviation должен быть -0.1813");
        assertClose(1.4500, summary.getMaxDeviation(), 1e-4, "Max deviation должен быть 1.4500");
        assertEquals(5, summary.getTotalPenaltyPoints(), "Сумма штрафа должна быть 5");
        assertTrue(!summary.isPassed(), "При 5 баллах заезд должен иметь статус НЕ СДАНО");
        assertEquals(2, summary.getViolations().size(), "Должно быть 2 нарушения (1.2 и 2.1)");
        System.out.printf(Locale.US, "  Факт: SDLP=%.4f м, mean=%.4f м, max=%.4f м, баллов=%d, вердикт=%s%n",
                summary.getSdlpMetric(), summary.getMeanDeviation(), summary.getMaxDeviation(),
                summary.getTotalPenaltyPoints(), summary.getStatusString());
    }

    private static void testPersistenceAfterReconnect(DatabaseConfig config) throws Exception {
        // Имитация перезапуска: создаем новый экземпляр репозитория и открываем новое соединение
        JdbcSimulatorRepository freshRepo = new JdbcSimulatorRepository(config);
        List<SessionViolation> saved = freshRepo.loadSavedViolations(3001);
        assertEquals(2, saved.size(), "После переподключения в БД должно читаться 2 нарушения для 3001");
        assertEquals("1.2", saved.get(0).getRuleCode(), "Первое нарушение в БД должно иметь код 1.2");
        assertEquals("2.1", saved.get(1).getRuleCode(), "Второе нарушение в БД должно иметь код 2.1");
        System.out.println("  Факт: из нового соединения прочитано записей=" + saved.size() +
                " (" + saved.get(0).getRuleCode() + ", " + saved.get(1).getRuleCode() + ")");
    }

    private static void testEmptySession3003(JdbcSimulatorRepository repo, SessionEvaluator evaluator) throws Exception {
        DrivingSession session = repo.loadSession(3003)
                .orElseThrow(() -> new AssertionError("Заезд 3003 отсутствует в БД"));
        assertEquals(0, session.getRawTelemetry().size(), "В заезде 3003 должно быть 0 точек");

        SessionSummary summary = evaluator.evaluate(session, 3, 0.40);
        repo.saveSessionViolations(3003, summary.getViolations());

        assertClose(0.0, summary.getSdlpMetric(), 1e-6, "SDLP пустого заезда должен быть 0.0");
        assertEquals(0, summary.getTotalPenaltyPoints(), "Баллы пустого заезда должны быть 0");
        assertTrue(summary.isPassed(), "Пустой заезд без нарушений не должен вызывать ошибку");
        System.out.printf(Locale.US, "  Факт: точек=%d, SDLP=%.4f м, исключений=нет%n",
                session.getRawTelemetry().size(), summary.getSdlpMetric());
    }

    private static void testPenaltyThreshold3004(JdbcSimulatorRepository repo, SessionEvaluator evaluator) throws Exception {
        DrivingSession session = repo.loadSession(3004)
                .orElseThrow(() -> new AssertionError("Заезд 3004 отсутствует в БД"));
        SessionSummary summary = evaluator.evaluate(session, 3, 0.40);
        repo.saveSessionViolations(3004, summary.getViolations());

        assertEquals(1, summary.getViolations().size(), "Должно быть 1 нарушение (наезд FZ-02)");
        assertEquals("1.2", summary.getViolations().get(0).getRuleCode(), "Ожидался код 1.2");
        assertEquals(3, summary.getTotalPenaltyPoints(), "Штраф должен быть ровно 3 балла");
        assertTrue(summary.isPassed(), "3 < 5 -> заезд должен быть СДАНО");
        System.out.printf(Locale.US, "  Факт: SDLP=%.4f м (<= 0.40), штраф=%d (< 5), вердикт=%s%n",
                summary.getSdlpMetric(), summary.getTotalPenaltyPoints(), summary.getStatusString());
    }

    private static void testExactSdlpBoundary3005(JdbcSimulatorRepository repo, SessionEvaluator evaluator) throws Exception {
        DrivingSession session = repo.loadSession(3005)
                .orElseThrow(() -> new AssertionError("Заезд 3005 отсутствует в БД"));
        SessionSummary summary = evaluator.evaluate(session, 3, 0.40);
        repo.saveSessionViolations(3005, summary.getViolations());

        assertClose(0.4000, summary.getSdlpMetric(), 1e-4, "SDLP должен быть ровно 0.4000 м");
        assertEquals(0, summary.getViolations().size(), "На точной границе 0.40 правило 2.1 не должно сработать");
        assertTrue(summary.isPassed(), "При SDLP=0.4000 и 0 штрафов заезд должен быть СДАНО");
        System.out.printf(Locale.US, "  Факт: SDLP=%.4f м, нарушений=%d, вердикт=%s%n",
                summary.getSdlpMetric(), summary.getViolations().size(), summary.getStatusString());
    }

    private static void testMissingSession9999(JdbcSimulatorRepository repo) throws Exception {
        Optional<DrivingSession> opt = repo.loadSession(9999);
        assertTrue(!opt.isPresent(), "Для несуществующего session_id=9999 должен возвращаться empty Optional");
        System.out.println("  Факт: loadSession(9999).isPresent() == false, состояние БД не изменено");
    }

    private static void testCategoryMismatchRollback(JdbcSimulatorRepository repo) throws Exception {
        int beforeSessions = repo.countSessions();
        boolean rejected = false;
        String msg = "";
        try {
            repo.registerSessionWithTelemetry(102, 201, 1, "А111АА77", Collections.emptyList());
        } catch (IllegalArgumentException ex) {
            rejected = true;
            msg = ex.getMessage();
        }
        int afterSessions = repo.countSessions();
        assertTrue(rejected, "Регистрация курсанта кат. D к инструктору B/C должна быть отклонена");
        assertEquals(beforeSessions, afterSessions, "Количество заездов в БД не должно измениться");
        System.out.println("  Факт: отказ \"" + msg + "\", строк driving_session=" + afterSessions);
    }

    private static void testTransactionRollbackOnCheckConstraint(JdbcSimulatorRepository repo) throws Exception {
        int beforeSessions = repo.countSessions();
        int beforePoints = repo.countTelemetryPoints();

        List<TelemetryPoint> badPoints = Arrays.asList(
                new TelemetryPoint(0, 0, 0.0, 0.0, 2.0, 5.0, 0.0),
                new TelemetryPoint(0, 1, 1.0, 2.0, 2.0, -15.0, 0.0) // Нарушает CHECK (speed_kmh >= 0)
        );

        boolean sqlRejected = false;
        String sqlErr = "";
        try {
            repo.registerSessionWithTelemetry(101, 201, 1, "В999ОР777", badPoints);
        } catch (SQLException ex) {
            sqlRejected = true;
            sqlErr = ex.getSQLState();
        }

        int afterSessions = repo.countSessions();
        int afterPoints = repo.countTelemetryPoints();

        assertTrue(sqlRejected, "PostgreSQL должен отклонить вставку отрицательной скорости по CHECK");
        assertEquals(beforeSessions, afterSessions, "Транзакция должна откатить и новый driving_session");
        assertEquals(beforePoints, afterPoints, "Транзакция должна откатить и 1-ю валидную точку телеметрии");
        System.out.printf("  Факт: SQLState=%s, откат выполнен -> sessions %d==%d, points %d==%d%n",
                sqlErr, beforeSessions, afterSessions, beforePoints, afterPoints);
    }

    private static void assertTrue(boolean cond, String message) {
        if (!cond) throw new AssertionError(message);
    }

    private static void assertEquals(int expected, int actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + " (ожидалось " + expected + ", получено " + actual + ")");
        }
    }

    private static void assertEquals(String expected, String actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (ожидалось '" + expected + "', получено '" + actual + "')");
        }
    }

    private static void assertClose(double expected, double actual, double eps, String message) {
        if (Math.abs(expected - actual) > eps) {
            throw new AssertionError(String.format(Locale.US, "%s (ожидалось %.4f, получено %.4f)", message, expected, actual));
        }
    }
}
