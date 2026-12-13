# Объектно-ориентированный программный комплекс симуляции и анализа телеметрии автодрома (Java + PostgreSQL, КТ4)

Данный программный модуль объединяет объектно-ориентированное ядро оценки контрольных заездов на автодроме (КТ3) с постоянным реляционным хранилищем в **СУБД PostgreSQL** через драйвер **JDBC** (КТ4).

---

## 1. Стек и версии окружения

* **Язык и JDK**: Eclipse Temurin **OpenJDK 11.0.30+7** (совместимость: Java 11 и новее).
* **СУБД**: **PostgreSQL 18.4** (SQL-скрипты полностью совместимы с PostgreSQL 16+).
* **Инструмент сборки**: автономная компиляция средствами стандартного компилятора `javac` (без обязательной установки Maven/Gradle).
* **Зависимости**: официальный JDBC-драйвер PostgreSQL `org.postgresql:postgresql:42.7.13` (`lib/postgresql-42.7.13.jar`).
  * Если в каталоге `src/java/lib/` отсутствует `.jar` (при клонировании чистого Git-репозитория, где `*.jar` исключены в `.gitignore`), скачайте драйвер из Maven Central:
    ```powershell
    mkdir lib -Force
    Invoke-WebRequest -Uri "https://repo1.maven.org/maven2/org/postgresql/postgresql/42.7.13/postgresql-42.7.13.jar" -OutFile "lib/postgresql-42.7.13.jar"
    ```
* **Среда разработки и администрирования БД**: IntelliJ IDEA 2026.2.3, DBeaver 26.2.2 / `psql` 18.4.

---

## 2. Архитектура и связь с базой данных

* `ru.mirea.simulator.model` — 10 доменных сущностей (`Student`, `Instructor`, `Exercise`, `ReferenceNode`, `ForbiddenZone`, `ZoneVertex`, `DrivingSession`, `TelemetryPoint`, `SessionViolation`, `SessionSummary`), отображённых на 11 таблиц физической схемы БД (3НФ).
* `ru.mirea.simulator.filter` — интерфейс `TelemetryFilter` (паттерн «Стратегия») с реализациями `MovingAverageFilter` ($w = 3$) и `PassThroughFilter`.
* `ru.mirea.simulator.rule` — абстрактный класс `PenaltyRule` и полиморфные наследники `BoundaryViolationRule`, `LateralDeviationRule`.
* `ru.mirea.simulator.algorithm` — алгоритмы КТ2/КТ3: `SdlpCalculator` ($O(n \cdot r)$) и `BoundaryChecker` (Ray-Casting, $O(n \cdot m \cdot v)$).
* `ru.mirea.simulator.service` — `SessionEvaluator` (конвейер оценки заезда и подсчёта баллов).
* `ru.mirea.simulator.db` — слой доступа к данным (DAO / JDBC):
  * `DatabaseConfig` — загрузка параметров подключения из переменных окружения (`DB_URL`, `DB_USER`, `DB_PASSWORD` / `PGPASSWORD`) или локального игнорируемого файла `db.properties`;
  * `JdbcSimulatorRepository` — параметризованные запросы `PreparedStatement` и транзакционное сохранение/регистрация (`setAutoCommit(false)` / `commit()` / `rollback()`).
* `ru.mirea.simulator.test` — `SimulatorDbTestSuite` (9 автоматизированных интеграционных, граничных и негативных тестов против живой БД).
* `ru.mirea.simulator.Main` — точка входа CLI-приложения (отделение ввода/вывода от бизнес-логики и слоя БД).

---

## 3. Разворачивание базы данных с нуля

Из корня проекта выполните в `psql` (укажите путь к `psql.exe`, в Windows по умолчанию используется кодировка клиента UTF-8):

1. **Создание отдельного пользователя и базы данных** (от имени суперпользователя `postgres`):
   ```sql
   CREATE USER sim_user WITH PASSWORD 'sim_pass';
   CREATE DATABASE driving_simulator OWNER sim_user;
   ```
2. **Создание схемы таблиц, ограничений и индексов (`db/schema.sql`)**:
   ```powershell
   $env:PGPASSWORD = "sim_pass"
   psql -h localhost -p 5432 -U sim_user -d driving_simulator -v ON_ERROR_STOP=1 -f ../../db/schema.sql
   ```
3. **Загрузка демонстрационных и тестовых данных (`db/seed.sql`)**:
   ```powershell
   psql -h localhost -p 5432 -U sim_user -d driving_simulator -v ON_ERROR_STOP=1 -f ../../db/seed.sql
   ```
   *(Повторный запуск `db/seed.sql` полностью восстанавливает исходное состояние таблиц.)*

---

## 4. Настройка подключения без публикации секретов

Пароли **не хранятся** в исходном коде и исключены из Git через `.gitignore` (`db.properties`, `.env`). Задайте параметры одним из способов:

* **Вариант А (переменные окружения, PowerShell)**:
  ```powershell
  $env:DB_URL = "jdbc:postgresql://localhost:5432/driving_simulator"
  $env:DB_USER = "sim_user"
  $env:DB_PASSWORD = "<ваш_пароль>"
  ```
* **Вариант Б (локальный файл `db.properties`)**:
  Скопируйте `src/java/db.properties.example` в `src/java/db.properties` и впишите локальный пароль в `db.password=...`.

---

## 5. Команды сборки, запуска и тестирования

Все команды выполняются из каталога `src/java`:

### Шаг 1. Компиляция
```powershell
javac -encoding UTF-8 -d out (Get-ChildItem -Path ru -Recurse -Filter *.java).FullName
```
*(Linux/macOS: `javac -encoding UTF-8 -d out $(find ru -name "*.java")`)*

### Шаг 2. Запуск основной программы (чтение из БД, расчёт и сохранение нарушений)
```powershell
# Оценка эталонного заезда № 3001 с транзакционной записью в таблицу session_violation:
java "-Dfile.encoding=UTF-8" -cp "out;lib/postgresql-42.7.13.jar" ru.mirea.simulator.Main --evaluate 3001

# Чтение ранее сохраненных результатов после перезапуска программы (без пересчета):
java "-Dfile.encoding=UTF-8" -cp "out;lib/postgresql-42.7.13.jar" ru.mirea.simulator.Main --report 3001

# Автономный режим чтения JSON (совместимость с КТ3):
java "-Dfile.encoding=UTF-8" -cp "out;lib/postgresql-42.7.13.jar" ru.mirea.simulator.Main --json test_data.json
```
*(На Linux/macOS разделитель в `-cp` — двоеточие `:` вместо `;`.)*

### Пример входных данных и ожидаемого результата (`--evaluate 3001`)
Вход: заезд `session_id = 3001` из БД (`seed.sql`: курсант Петров Д.К., 20 точек телеметрии, 2 запретные зоны `FZ-01`, `FZ-02`, порог `max_penalty_points = 5`).

Ожидаемый и фактический вывод:
```text
Запуск программного комплекса симулятора автодрома (Java 11.0.30, КТ4 + PostgreSQL)...
Подключение к PostgreSQL и загрузка данных заезда № 3001...
Загружено точек телеметрии из БД: 20.
Результаты сохранены в PostgreSQL (таблица session_violation: 2 записей).
================================================================================
========== ЭКЗАМЕНАЦИОННЫЙ ПРОТОКОЛ КОНТРОЛЬНОГО ЗАЕЗДА ========================
================================================================================
Сессия №:               3001
Курсант:                Петров Дмитрий Константинович
Инструктор:             Иванов Сергей Павлович
Учебный автомобиль:     О721КМ777
Выполняемое упражнение: Упражнение № 1 «Параллельная парковка задним ходом»
--------------------------------------------------------------------------------
РАСЧЁТНЫЕ ПОКАЗАТЕЛИ КИНЕМАТИКИ И ТЕЛЕМЕТРИИ (АЛГОРИТМ 1):
  * Стандартное отклонение от оси (SDLP): 0.4826 м
  * Среднее боковое смещение:             -0.1813 м
  * Максимальный вылет от оси полосы:     1.4500 м
--------------------------------------------------------------------------------
РЕЗУЛЬТАТЫ ДЕТЕКТИРОВАНИЯ ЗОН НАРУШЕНИЙ (АЛГОРИТМ 2, RAY-CASTING):
№   | Время, с | Код  | Баллы | Описание нарушения
--------------------------------------------------------------------------------
1   | 7.0      | 1.2  | 3     | Сбивание разметочного оборудования (конусов) или
    -> Детали: Зафиксирован наезд на координаты (14.4333, 0.5500) зоны Зона контрольных оградительных конусов парковочного кармана
2   | итог     | 2.1  | 2     | Превышение порога стабильности полосы (SDLP=0.48
    -> Детали: Нестабильное руление, повышенная амплитуда боковых колебаний автомобиля
================================================================================
ИТОГОВЫЙ РЕЗУЛЬТАТ ЗАЕЗДА:
  Начислено штрафных баллов: 5 (допустимо: < 5)
  РЕШЕНИЕ СИСТЕМЫ:           [НЕ СДАНО (ПЕРЕСДАЧА)]
================================================================================
```

### Шаг 3. Повтор автоматизированных тестов и проверка в БД
```powershell
# 1. Сброс БД в исходное состояние (при необходимости):
psql -h localhost -p 5432 -U sim_user -d driving_simulator -v ON_ERROR_STOP=1 -f ../../db/seed.sql

# 2. Запуск 9 интеграционных, граничных и негативных тестов (SimulatorDbTestSuite):
java "-Dfile.encoding=UTF-8" -cp "out;lib/postgresql-42.7.13.jar" ru.mirea.simulator.test.SimulatorDbTestSuite

# 3. Проверка состояния таблиц и сохраненных нарушений контрольными SQL-запросами:
psql -h localhost -p 5432 -U sim_user -d driving_simulator -f ../../db/queries.sql
```
Подробные сценарии тестирования (исходные данные, шаги восстановления и фактические результаты) приведены в `tests/test_cases.md`.
