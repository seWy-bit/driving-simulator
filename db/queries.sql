-- ============================================================================
-- Контрольные SQL-запросы для проверки состояния и результатов операций (КТ4)
-- ============================================================================

-- 1. Проверка наполнения справочников и количества точек телеметрии по заездам
SELECT
    ds.session_id,
    s.full_name AS student_name,
    i.full_name AS instructor_name,
    e.title     AS exercise_title,
    ds.vehicle_reg_number,
    COUNT(tp.point_index) AS telemetry_points_count
FROM driving_session ds
JOIN student s    ON s.student_id = ds.student_id
JOIN instructor i ON i.instructor_id = ds.instructor_id
JOIN exercise e   ON e.exercise_id = ds.exercise_id
LEFT JOIN telemetry_point tp ON tp.session_id = ds.session_id
GROUP BY ds.session_id, s.full_name, i.full_name, e.title, ds.vehicle_reg_number
ORDER BY ds.session_id;

-- 2. Детальный журнал зафиксированных нарушений по каждому заезду (результат работы Java-комплекса)
SELECT
    sv.session_id,
    sv.record_id,
    pr.code AS rule_code,
    pr.penalty_points,
    sv.timestamp_offset,
    sv.coord_x,
    sv.coord_y,
    sv.comment
FROM session_violation sv
JOIN penalty_rule pr ON pr.violation_type_id = sv.violation_type_id
ORDER BY sv.session_id, sv.record_id;

-- 3. Сводная ведомость итоговых оценок заездов на основе сохраненных нарушений
SELECT
    ds.session_id,
    s.full_name AS student_name,
    COALESCE(SUM(pr.penalty_points), 0) AS total_penalty_points,
    e.max_penalty_points,
    CASE
        WHEN COALESCE(SUM(pr.penalty_points), 0) < e.max_penalty_points
        THEN 'СДАНО (ЗАЧЁТ)'
        ELSE 'НЕ СДАНО (ПЕРЕСДАЧА)'
    END AS verdict
FROM driving_session ds
JOIN student s  ON s.student_id = ds.student_id
JOIN exercise e ON e.exercise_id = ds.exercise_id
LEFT JOIN session_violation sv ON sv.session_id = ds.session_id
LEFT JOIN penalty_rule pr      ON pr.violation_type_id = sv.violation_type_id
GROUP BY ds.session_id, s.full_name, e.max_penalty_points
ORDER BY ds.session_id;

-- 4. Проверка геометрических конфигураций запретных зон и правил
SELECT
    fz.zone_id,
    e.title AS exercise_title,
    fz.rule_code,
    pr.penalty_points,
    COUNT(zv.vertex_index) AS vertices_count
FROM forbidden_zone fz
JOIN exercise e      ON e.exercise_id = fz.exercise_id
JOIN penalty_rule pr ON pr.code = fz.rule_code
LEFT JOIN zone_vertex zv ON zv.zone_id = fz.zone_id
GROUP BY fz.zone_id, e.title, fz.rule_code, pr.penalty_points
ORDER BY fz.zone_id;
