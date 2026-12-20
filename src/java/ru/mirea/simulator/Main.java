package ru.mirea.simulator;

import ru.mirea.simulator.algorithm.BoundaryChecker;
import ru.mirea.simulator.algorithm.SdlpCalculator;
import ru.mirea.simulator.db.DatabaseConfig;
import ru.mirea.simulator.db.JdbcSimulatorRepository;
import ru.mirea.simulator.filter.MovingAverageFilter;
import ru.mirea.simulator.filter.TelemetryFilter;
import ru.mirea.simulator.model.*;
import ru.mirea.simulator.rule.BoundaryViolationRule;
import ru.mirea.simulator.rule.LateralDeviationRule;
import ru.mirea.simulator.rule.PenaltyRule;
import ru.mirea.simulator.service.SessionEvaluator;
import ru.mirea.simulator.util.SimpleJsonParser;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.*;

/**
 * Главный исполняемый класс (КТ4: ООП-комплекс + PostgreSQL через JDBC).
 * Режимы запуска:
 *   java ... ru.mirea.simulator.Main                     -> оценка заезда #3001 из PostgreSQL
 *   java ... ru.mirea.simulator.Main --evaluate 3001     -> расчет + транзакционное сохранение в БД
 *   java ... ru.mirea.simulator.Main --report 3001       -> чтение сохраненного протокола из БД
 *   java ... ru.mirea.simulator.Main --json test_data.json -> автономный режим чтения JSON (КТ3)
 */
public class Main {
    private static final int DEFAULT_SESSION_ID = 3001;
    private static final int FILTER_WINDOW_SIZE = 3;
    private static final double MAX_ALLOWED_SDLP = 0.40;

    public static void main(String[] args) {
        String javaVer = System.getProperty("java.version");
        System.out.println("Запуск программного комплекса симулятора автодрома (Java " + javaVer + ", КТ4 + PostgreSQL)...");

        try {
            if (args.length >= 2 && "--json".equalsIgnoreCase(args[0])) {
                runJsonMode(args[1]);
                return;
            }
            if (args.length == 1 && args[0].toLowerCase(Locale.ROOT).endsWith(".json")) {
                runJsonMode(args[0]);
                return;
            }

            DatabaseConfig config = DatabaseConfig.load();
            JdbcSimulatorRepository repo = new JdbcSimulatorRepository(config);

            String mode = (args.length > 0) ? args[0].trim() : "--evaluate";
            if ("--report".equalsIgnoreCase(mode)) {
                int sessionId = parseSessionId(args, 1, DEFAULT_SESSION_ID);
                runReportFromDb(repo, sessionId);
            } else if ("--evaluate".equalsIgnoreCase(mode)) {
                int sessionId = parseSessionId(args, 1, DEFAULT_SESSION_ID);
                runEvaluateFromDb(repo, sessionId);
            } else if (isInteger(mode)) {
                runEvaluateFromDb(repo, Integer.parseInt(mode));
            } else if ("--help".equalsIgnoreCase(mode) || "-h".equalsIgnoreCase(mode)) {
                printUsage();
            } else {
                System.err.println("Неизвестная команда: " + mode);
                printUsage();
                System.exit(1);
            }
        } catch (IllegalArgumentException | IllegalStateException ex) {
            System.err.println("Ошибка входных данных или конфигурации: " + ex.getMessage());
            System.exit(1);
        } catch (SQLException ex) {
            System.err.println("Ошибка взаимодействия с БД PostgreSQL: " + ex.getMessage());
            System.exit(2);
        } catch (Exception ex) {
            System.err.println("Непредвиденная ошибка выполнения: " + ex.getMessage());
            ex.printStackTrace();
            System.exit(3);
        }
    }

    private static void runEvaluateFromDb(JdbcSimulatorRepository repo, int sessionId) throws SQLException {
        System.out.println("Подключение к PostgreSQL и загрузка данных заезда № " + sessionId + "...");
        Optional<DrivingSession> sessionOpt = repo.loadSession(sessionId);
        if (!sessionOpt.isPresent()) {
            throw new IllegalArgumentException("Заезд с session_id=" + sessionId + " не найден в базе данных.");
        }

        DrivingSession session = sessionOpt.get();
        List<PenaltyRule> rules = repo.loadPenaltyRules();
        System.out.printf("Загружено точек телеметрии из БД: %d.%n", session.getRawTelemetry().size());

        SessionEvaluator evaluator = new SessionEvaluator(
                new MovingAverageFilter(),
                new SdlpCalculator(),
                new BoundaryChecker(),
                rules
        );

        SessionSummary summary = evaluator.evaluate(session, FILTER_WINDOW_SIZE, MAX_ALLOWED_SDLP);

        // Транзакционное сохранение нарушений в PostgreSQL
        repo.saveSessionViolations(sessionId, summary.getViolations());
        System.out.printf("Результаты сохранены в PostgreSQL (таблица session_violation: %d записей).%n",
                summary.getViolations().size());

        displayConsoleReport(summary, session.getExercise().getMaxPenaltyPoints());
    }

    private static void runReportFromDb(JdbcSimulatorRepository repo, int sessionId) throws SQLException {
        System.out.println("Чтение сохраненного протокола заезда № " + sessionId + " из PostgreSQL...");
        Optional<DrivingSession> sessionOpt = repo.loadSession(sessionId);
        if (!sessionOpt.isPresent()) {
            throw new IllegalArgumentException("Заезд с session_id=" + sessionId + " не найден в базе данных.");
        }

        DrivingSession session = sessionOpt.get();
        List<SessionViolation> savedViolations = repo.loadSavedViolations(sessionId);

        int totalPenalty = 0;
        for (SessionViolation v : savedViolations) {
            totalPenalty += v.getPenaltyPoints();
        }
        int maxAllowed = session.getExercise().getMaxPenaltyPoints();
        boolean isPassed = totalPenalty < maxAllowed;

        System.out.println("================================================================================");
        System.out.println("========== СОХРАНЕННЫЙ ПРОТОКОЛ ЗАЕЗДА (ЧТЕНИЕ ИЗ POSTGRESQL) ==================");
        System.out.println("================================================================================");
        System.out.printf("Сессия №:               %d%n", session.getSessionId());
        System.out.printf("Курсант:                %s%n", session.getStudent().getFullName());
        System.out.printf("Инструктор:             %s%n", session.getInstructor().getFullName());
        System.out.printf("Учебный автомобиль:     %s%n", session.getVehicleRegNumber());
        System.out.printf("Выполняемое упражнение: %s%n", session.getExercise().getTitle());
        System.out.println("--------------------------------------------------------------------------------");
        printViolationsBlock(savedViolations);
        System.out.println("================================================================================");
        System.out.printf("  Зафиксировано нарушений в БД: %d%n", savedViolations.size());
        System.out.printf("  Суммарный штраф из БД:        %d (допустимо: < %d)%n", totalPenalty, maxAllowed);
        System.out.printf("  РЕШЕНИЕ СИСТЕМЫ:              [%s]%n",
                isPassed ? "СДАНО (ЗАЧЁТ)" : "НЕ СДАНО (ПЕРЕСДАЧА)");
        System.out.println("================================================================================");
    }

    private static void runJsonMode(String jsonPath) throws Exception {
        File file = resolveJsonFile(jsonPath);
        if (file == null || !file.exists()) {
            throw new IllegalArgumentException("Файл набора данных не найден: " + jsonPath);
        }

        System.out.println("Загрузка данных из JSON: " + file.getAbsolutePath() + "...");
        String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) SimpleJsonParser.parse(content);

        @SuppressWarnings("unchecked")
        Map<String, Object> sMap = ((List<Map<String, Object>>) data.get("students")).get(0);
        Student student = new Student(
                ((Number) sMap.get("student_id")).intValue(),
                (String) sMap.get("full_name"),
                (String) sMap.get("passport_data"),
                (String) sMap.get("category"),
                (String) sMap.get("phone_number"),
                (String) sMap.get("medical_cert_number")
        );

        @SuppressWarnings("unchecked")
        Map<String, Object> iMap = ((List<Map<String, Object>>) data.get("instructors")).get(0);
        Instructor instructor = new Instructor(
                ((Number) iMap.get("instructor_id")).intValue(),
                (String) iMap.get("full_name"),
                (String) iMap.get("license_number"),
                (String) iMap.get("phone_number")
        );
        instructor.addCategory(student.getCategory());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rulesRaw = (List<Map<String, Object>>) data.get("penalty_rules");
        List<PenaltyRule> penaltyRules = new ArrayList<>();
        for (Map<String, Object> rMap : rulesRaw) {
            int id = ((Number) rMap.get("violation_type_id")).intValue();
            String code = (String) rMap.get("code");
            String desc = (String) rMap.get("description");
            int pts = ((Number) rMap.get("penalty_points")).intValue();
            if ("2.1".equals(code)) {
                penaltyRules.add(new LateralDeviationRule(id, code, desc, pts, MAX_ALLOWED_SDLP));
            } else {
                penaltyRules.add(new BoundaryViolationRule(id, code, desc, pts));
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> eMap = ((List<Map<String, Object>>) data.get("exercises")).get(0);
        Exercise exercise = new Exercise(
                ((Number) eMap.get("exercise_id")).intValue(),
                (String) eMap.get("title"),
                ((Number) eMap.get("max_duration_sec")).intValue(),
                ((Number) eMap.get("max_penalty_points")).intValue()
        );

        @SuppressWarnings("unchecked")
        List<List<Number>> refCenterline = (List<List<Number>>) eMap.get("reference_centerline");
        for (List<Number> pt : refCenterline) {
            exercise.addReferenceNode(pt.get(0).doubleValue(), pt.get(1).doubleValue());
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> zonesRaw = (List<Map<String, Object>>) eMap.get("forbidden_zones");
        for (Map<String, Object> zMap : zonesRaw) {
            ForbiddenZone fz = new ForbiddenZone(
                    (String) zMap.get("zone_id"),
                    exercise.getExerciseId(),
                    (String) zMap.get("rule_code"),
                    (String) zMap.get("name")
            );
            @SuppressWarnings("unchecked")
            List<List<Number>> poly = (List<List<Number>>) zMap.get("polygon");
            for (List<Number> vertex : poly) {
                fz.addVertex(vertex.get(0).doubleValue(), vertex.get(1).doubleValue());
            }
            exercise.addForbiddenZone(fz);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> sessMap = (Map<String, Object>) data.get("driving_session");
        DrivingSession session = new DrivingSession(
                ((Number) sessMap.get("session_id")).intValue(),
                student,
                instructor,
                exercise,
                (String) sessMap.get("start_time"),
                (String) sessMap.get("vehicle_reg_number")
        );

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> telemRaw = (List<Map<String, Object>>) data.get("raw_telemetry");
        if (telemRaw == null) {
            telemRaw = Collections.emptyList();
        }
        int ptSeq = 0;
        for (Map<String, Object> tMap : telemRaw) {
            if (tMap == null) {
                continue;
            }
            Number pIdxNum = (Number) tMap.get("point_index");
            int ptIdx = (pIdxNum != null) ? pIdxNum.intValue() : ptSeq++;
            session.addRawPoint(new TelemetryPoint(
                    session.getSessionId(),
                    ptIdx,
                    ((Number) tMap.get("timestamp_sec")).doubleValue(),
                    ((Number) tMap.get("coord_x")).doubleValue(),
                    ((Number) tMap.get("coord_y")).doubleValue(),
                    ((Number) tMap.get("speed_kmh")).doubleValue(),
                    ((Number) tMap.get("steering_angle_deg")).doubleValue()
            ));
        }

        SessionEvaluator evaluator = new SessionEvaluator(
                new MovingAverageFilter(),
                new SdlpCalculator(),
                new BoundaryChecker(),
                penaltyRules
        );
        SessionSummary summary = evaluator.evaluate(session, FILTER_WINDOW_SIZE, MAX_ALLOWED_SDLP);
        displayConsoleReport(summary, exercise.getMaxPenaltyPoints());
    }

    private static File resolveJsonFile(String jsonPath) {
        File file = new File(jsonPath);
        if (file.exists()) return file;
        String[] searchPaths = {
                "src/java/" + jsonPath, "src/" + jsonPath, "data/" + jsonPath,
                "../" + jsonPath, "../src/java/" + jsonPath, "../src/" + jsonPath,
                "../../" + jsonPath, "../../src/java/" + jsonPath
        };
        for (String candidate : searchPaths) {
            File cand = new File(candidate);
            if (cand.exists()) return cand;
        }
        return null;
    }

    private static void displayConsoleReport(SessionSummary summary, int maxPenaltyPoints) {
        System.out.println("================================================================================");
        System.out.println("========== ЭКЗАМЕНАЦИОННЫЙ ПРОТОКОЛ КОНТРОЛЬНОГО ЗАЕЗДА ========================");
        System.out.println("================================================================================");
        System.out.printf("Сессия №:               %d%n", summary.getSessionId());
        System.out.printf("Курсант:                %s%n", summary.getStudentName());
        System.out.printf("Инструктор:             %s%n", summary.getInstructorName());
        System.out.printf("Учебный автомобиль:     %s%n", summary.getVehicleRegNumber());
        System.out.printf("Выполняемое упражнение: %s%n", summary.getExerciseTitle());
        System.out.println("--------------------------------------------------------------------------------");

        System.out.println("РАСЧЁТНЫЕ ПОКАЗАТЕЛИ КИНЕМАТИКИ И ТЕЛЕМЕТРИИ (АЛГОРИТМ 1):");
        System.out.printf(Locale.US, "  * Стандартное отклонение от оси (SDLP): %.4f м%n", summary.getSdlpMetric());
        System.out.printf(Locale.US, "  * Среднее боковое смещение:             %.4f м%n", summary.getMeanDeviation());
        System.out.printf(Locale.US, "  * Максимальный вылет от оси полосы:     %.4f м%n", summary.getMaxDeviation());
        System.out.println("--------------------------------------------------------------------------------");

        printViolationsBlock(summary.getViolations());

        System.out.println("================================================================================");
        System.out.println("ИТОГОВЫЙ РЕЗУЛЬТАТ ЗАЕЗДА:");
        System.out.printf("  Начислено штрафных баллов: %d (допустимо: < %d)%n",
                summary.getTotalPenaltyPoints(), maxPenaltyPoints);
        System.out.printf("  РЕШЕНИЕ СИСТЕМЫ:           [%s]%n", summary.getStatusString());
        System.out.println("================================================================================");
    }

    private static void printViolationsBlock(List<SessionViolation> violations) {
        System.out.println("РЕЗУЛЬТАТЫ ДЕТЕКТИРОВАНИЯ ЗОН НАРУШЕНИЙ (АЛГОРИТМ 2, RAY-CASTING):");
        if (violations == null || violations.isEmpty()) {
            System.out.println("  Нарушений границ упражнения и правил разметки не зафиксировано.");
            return;
        }
        System.out.printf("%-3s | %-8s | %-4s | %-5s | %-50s%n", "№", "Время, с", "Код", "Баллы", "Описание нарушения");
        System.out.println("--------------------------------------------------------------------------------");
        int idx = 1;
        for (SessionViolation v : violations) {
            String tsStr = (v.getTimestampOffset() != null)
                    ? String.format(Locale.US, "%.1f", v.getTimestampOffset())
                    : "итог";
            String desc = v.getRuleDescription();
            if (desc.length() > 48) desc = desc.substring(0, 48);
            System.out.printf("%-3d | %-8s | %-4s | %-5d | %-50s%n",
                    idx++, tsStr, v.getRuleCode(), v.getPenaltyPoints(), desc);
            if (v.getComment() != null) {
                System.out.println("    -> Детали: " + v.getComment());
            }
        }
    }

    private static int parseSessionId(String[] args, int index, int defaultVal) {
        if (args.length <= index) return defaultVal;
        try {
            return Integer.parseInt(args[index].trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Некорректный идентификатор заезда: " + args[index]);
        }
    }

    private static boolean isInteger(String s) {
        if (s == null || s.isEmpty()) return false;
        try {
            Integer.parseInt(s);
            return true;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private static void printUsage() {
        System.out.println("Использование:");
        System.out.println("  --evaluate <session_id>   Рассчитать и сохранить нарушения заезда в PostgreSQL (по умолчанию 3001)");
        System.out.println("  --report <session_id>     Прочитать ранее сохраненный протокол заезда из PostgreSQL");
        System.out.println("  --json <path>             Автономный расчет по JSON-файлу (совместимость с КТ3)");
    }
}
