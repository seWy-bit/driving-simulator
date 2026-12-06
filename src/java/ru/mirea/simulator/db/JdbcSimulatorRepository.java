package ru.mirea.simulator.db;

import ru.mirea.simulator.model.*;
import ru.mirea.simulator.rule.BoundaryViolationRule;
import ru.mirea.simulator.rule.LateralDeviationRule;
import ru.mirea.simulator.rule.PenaltyRule;

import java.sql.*;
import java.util.*;

/**
 * DAO-репозиторий для работы с реляционной БД PostgreSQL (JDBC + PreparedStatement).
 * Обеспечивает загрузку сущностей контрольного заезда и транзакционное сохранение нарушений.
 */
public class JdbcSimulatorRepository {
    private static final double DEFAULT_MAX_SDLP = 0.40;
    private final DatabaseConfig config;

    public JdbcSimulatorRepository(DatabaseConfig config) {
        this.config = config;
    }

    public List<PenaltyRule> loadPenaltyRules() throws SQLException {
        String sql = "SELECT violation_type_id, code, description, penalty_points " +
                     "FROM penalty_rule ORDER BY violation_type_id";
        List<PenaltyRule> rules = new ArrayList<>();
        try (Connection conn = config.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                int id = rs.getInt("violation_type_id");
                String code = rs.getString("code");
                String desc = rs.getString("description");
                int pts = rs.getInt("penalty_points");
                if ("2.1".equals(code)) {
                    rules.add(new LateralDeviationRule(id, code, desc, pts, DEFAULT_MAX_SDLP));
                } else {
                    rules.add(new BoundaryViolationRule(id, code, desc, pts));
                }
            }
        }
        return rules;
    }

    public Optional<DrivingSession> loadSession(int sessionId) throws SQLException {
        try (Connection conn = config.openConnection()) {
            return loadSessionWithConnection(conn, sessionId);
        }
    }

    private Optional<DrivingSession> loadSessionWithConnection(Connection conn, int sessionId) throws SQLException {
        String sql = "SELECT ds.session_id, ds.start_time, ds.vehicle_reg_number, " +
                     "       s.student_id, s.full_name AS s_name, s.passport_data, s.category AS s_cat, " +
                     "       s.phone_number AS s_phone, s.medical_cert_number, " +
                     "       i.instructor_id, i.full_name AS i_name, i.license_number, i.phone_number AS i_phone, " +
                     "       e.exercise_id, e.title AS ex_title, e.max_duration_sec, e.max_penalty_points " +
                     "FROM driving_session ds " +
                     "JOIN student s ON s.student_id = ds.student_id " +
                     "JOIN instructor i ON i.instructor_id = ds.instructor_id " +
                     "JOIN exercise e ON e.exercise_id = ds.exercise_id " +
                     "WHERE ds.session_id = ?";

        DrivingSession session;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Student student = new Student(
                        rs.getInt("student_id"),
                        rs.getString("s_name"),
                        rs.getString("passport_data"),
                        rs.getString("s_cat"),
                        rs.getString("s_phone"),
                        rs.getString("medical_cert_number")
                );
                Instructor instructor = new Instructor(
                        rs.getInt("instructor_id"),
                        rs.getString("i_name"),
                        rs.getString("license_number"),
                        rs.getString("i_phone")
                );
                loadInstructorCategories(conn, instructor);

                Exercise exercise = new Exercise(
                        rs.getInt("exercise_id"),
                        rs.getString("ex_title"),
                        rs.getInt("max_duration_sec"),
                        rs.getInt("max_penalty_points")
                );
                loadReferenceNodes(conn, exercise);
                loadForbiddenZones(conn, exercise);

                String startTime = rs.getTimestamp("start_time").toLocalDateTime().toString();
                session = new DrivingSession(
                        rs.getInt("session_id"),
                        student,
                        instructor,
                        exercise,
                        startTime,
                        rs.getString("vehicle_reg_number")
                );
            }
        }

        loadRawTelemetry(conn, session);
        for (SessionViolation v : loadSavedViolationsWithConnection(conn, sessionId)) {
            session.addViolation(v);
        }
        return Optional.of(session);
    }

    private void loadInstructorCategories(Connection conn, Instructor instructor) throws SQLException {
        String sql = "SELECT category FROM instructor_category WHERE instructor_id = ? ORDER BY category";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, instructor.getInstructorId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    instructor.addCategory(rs.getString("category"));
                }
            }
        }
    }

    private void loadReferenceNodes(Connection conn, Exercise exercise) throws SQLException {
        String sql = "SELECT coord_x, coord_y FROM reference_node WHERE exercise_id = ? ORDER BY node_index";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, exercise.getExerciseId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    exercise.addReferenceNode(rs.getDouble("coord_x"), rs.getDouble("coord_y"));
                }
            }
        }
    }

    private void loadForbiddenZones(Connection conn, Exercise exercise) throws SQLException {
        String zoneSql = "SELECT zone_id, rule_code, name FROM forbidden_zone WHERE exercise_id = ? ORDER BY zone_id";
        String vertexSql = "SELECT coord_x, coord_y FROM zone_vertex WHERE zone_id = ? ORDER BY vertex_index";
        try (PreparedStatement psZone = conn.prepareStatement(zoneSql);
             PreparedStatement psVert = conn.prepareStatement(vertexSql)) {
            psZone.setInt(1, exercise.getExerciseId());
            try (ResultSet rz = psZone.executeQuery()) {
                while (rz.next()) {
                    ForbiddenZone zone = new ForbiddenZone(
                            rz.getString("zone_id"),
                            exercise.getExerciseId(),
                            rz.getString("rule_code"),
                            rz.getString("name")
                    );
                    psVert.setString(1, zone.getZoneId());
                    try (ResultSet rv = psVert.executeQuery()) {
                        while (rv.next()) {
                            zone.addVertex(rv.getDouble("coord_x"), rv.getDouble("coord_y"));
                        }
                    }
                    exercise.addForbiddenZone(zone);
                }
            }
        }
    }

    private void loadRawTelemetry(Connection conn, DrivingSession session) throws SQLException {
        String sql = "SELECT point_index, timestamp_sec, coord_x, coord_y, speed_kmh, steering_angle_deg " +
                     "FROM telemetry_point WHERE session_id = ? ORDER BY point_index";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, session.getSessionId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    session.addRawPoint(new TelemetryPoint(
                            session.getSessionId(),
                            rs.getInt("point_index"),
                            rs.getDouble("timestamp_sec"),
                            rs.getDouble("coord_x"),
                            rs.getDouble("coord_y"),
                            rs.getDouble("speed_kmh"),
                            rs.getDouble("steering_angle_deg")
                    ));
                }
            }
        }
    }

    public List<SessionViolation> loadSavedViolations(int sessionId) throws SQLException {
        try (Connection conn = config.openConnection()) {
            return loadSavedViolationsWithConnection(conn, sessionId);
        }
    }

    private List<SessionViolation> loadSavedViolationsWithConnection(Connection conn, int sessionId) throws SQLException {
        String sql = "SELECT sv.session_id, sv.record_id, sv.violation_type_id, pr.code, pr.description, " +
                     "       pr.penalty_points, sv.timestamp_offset, sv.coord_x, sv.coord_y, sv.comment " +
                     "FROM session_violation sv " +
                     "JOIN penalty_rule pr ON pr.violation_type_id = sv.violation_type_id " +
                     "WHERE sv.session_id = ? " +
                     "ORDER BY sv.record_id";
        List<SessionViolation> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    double tsVal = rs.getDouble("timestamp_offset");
                    Double tsObj = rs.wasNull() ? null : tsVal;
                    double xVal = rs.getDouble("coord_x");
                    Double xObj = rs.wasNull() ? null : xVal;
                    double yVal = rs.getDouble("coord_y");
                    Double yObj = rs.wasNull() ? null : yVal;

                    list.add(new SessionViolation(
                            rs.getInt("session_id"),
                            rs.getInt("record_id"),
                            rs.getInt("violation_type_id"),
                            rs.getString("code"),
                            rs.getString("description"),
                            rs.getInt("penalty_points"),
                            tsObj,
                            xObj,
                            yObj,
                            null,
                            null,
                            rs.getString("comment")
                    ));
                }
            }
        }
        return list;
    }

    /**
     * Атомарное транзакционное сохранение зафиксированных нарушений по заезду.
     * Перед записью очищает прошлые нарушения заезда (идемпотентный пересчет).
     */
    public void saveSessionViolations(int sessionId, List<SessionViolation> violations) throws SQLException {
        String deleteSql = "DELETE FROM session_violation WHERE session_id = ?";
        String insertSql = "INSERT INTO session_violation " +
                           "(session_id, record_id, violation_type_id, timestamp_offset, coord_x, coord_y, comment) " +
                           "VALUES (?, ?, ?, ?, ?, ?, ?)";

        try (Connection conn = config.openConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement psDel = conn.prepareStatement(deleteSql)) {
                    psDel.setInt(1, sessionId);
                    psDel.executeUpdate();
                }

                if (violations != null && !violations.isEmpty()) {
                    try (PreparedStatement psIns = conn.prepareStatement(insertSql)) {
                        for (SessionViolation v : violations) {
                            psIns.setInt(1, sessionId);
                            psIns.setInt(2, v.getRecordId());
                            psIns.setInt(3, v.getViolationTypeId());
                            setNullableDouble(psIns, 4, v.getTimestampOffset());
                            setNullableDouble(psIns, 5, v.getCoordX());
                            setNullableDouble(psIns, 6, v.getCoordY());
                            psIns.setString(7, v.getComment());
                            psIns.addBatch();
                        }
                        psIns.executeBatch();
                    }
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    /**
     * Транзакционная регистрация нового заезда и пакета сырых точек телеметрии.
     * Проверяет соответствие категории курсанта и допусков инструктора до начала записи.
     */
    public int registerSessionWithTelemetry(int studentId, int instructorId, int exerciseId,
                                            String vehicleRegNumber, List<TelemetryPoint> points) throws SQLException {
        try (Connection conn = config.openConnection()) {
            String studentCat = fetchStudentCategory(conn, studentId);
            Set<String> instCats = fetchInstructorCategories(conn, instructorId);
            if (!instCats.contains(studentCat.toUpperCase())) {
                throw new IllegalArgumentException(
                        "Нарушение бизнес-правила: инструктор #" + instructorId +
                        " не имеет допуска к категории '" + studentCat + "' курсанта #" + studentId
                );
            }

            conn.setAutoCommit(false);
            try {
                String insertSess = "INSERT INTO driving_session (student_id, instructor_id, exercise_id, start_time, vehicle_reg_number) " +
                                    "VALUES (?, ?, ?, CURRENT_TIMESTAMP, ?) RETURNING session_id";
                int newSessionId;
                try (PreparedStatement ps = conn.prepareStatement(insertSess)) {
                    ps.setInt(1, studentId);
                    ps.setInt(2, instructorId);
                    ps.setInt(3, exerciseId);
                    ps.setString(4, vehicleRegNumber);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        newSessionId = rs.getInt(1);
                    }
                }

                if (points != null && !points.isEmpty()) {
                    String insertPt = "INSERT INTO telemetry_point " +
                                      "(session_id, point_index, timestamp_sec, coord_x, coord_y, speed_kmh, steering_angle_deg) " +
                                      "VALUES (?, ?, ?, ?, ?, ?, ?)";
                    try (PreparedStatement ps = conn.prepareStatement(insertPt)) {
                        for (int i = 0; i < points.size(); i++) {
                            TelemetryPoint pt = points.get(i);
                            ps.setInt(1, newSessionId);
                            ps.setInt(2, i);
                            ps.setDouble(3, pt.getTimestampSec());
                            ps.setDouble(4, pt.getCoordX());
                            ps.setDouble(5, pt.getCoordY());
                            ps.setDouble(6, pt.getSpeedKmh());
                            ps.setDouble(7, pt.getSteeringAngleDeg());
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }
                conn.commit();
                return newSessionId;
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    public int countSessions() throws SQLException {
        return countRows("SELECT COUNT(*) FROM driving_session");
    }

    public int countTelemetryPoints() throws SQLException {
        return countRows("SELECT COUNT(*) FROM telemetry_point");
    }

    public int countViolationsForSession(int sessionId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM session_violation WHERE session_id = ?";
        try (Connection conn = config.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    public void deleteSession(int sessionId) throws SQLException {
        String sql = "DELETE FROM driving_session WHERE session_id = ?";
        try (Connection conn = config.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, sessionId);
            ps.executeUpdate();
        }
    }

    private int countRows(String sql) throws SQLException {
        try (Connection conn = config.openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private String fetchStudentCategory(Connection conn, int studentId) throws SQLException {
        String sql = "SELECT category FROM student WHERE student_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Курсант с ID=" + studentId + " не найден в БД.");
                }
                return rs.getString("category");
            }
        }
    }

    private Set<String> fetchInstructorCategories(Connection conn, int instructorId) throws SQLException {
        String sql = "SELECT category FROM instructor_category WHERE instructor_id = ?";
        Set<String> set = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, instructorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    set.add(rs.getString("category").toUpperCase());
                }
            }
        }
        if (set.isEmpty()) {
            // Проверим существование инструктора вообще
            try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM instructor WHERE instructor_id = ?")) {
                ps.setInt(1, instructorId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalArgumentException("Инструктор с ID=" + instructorId + " не найден в БД.");
                    }
                }
            }
        }
        return set;
    }

    private static void setNullableDouble(PreparedStatement ps, int index, Double val) throws SQLException {
        if (val == null) {
            ps.setNull(index, Types.DOUBLE);
        } else {
            ps.setDouble(index, val);
        }
    }
}
