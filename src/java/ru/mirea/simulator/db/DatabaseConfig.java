package ru.mirea.simulator.db;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Конфигурация подключения к PostgreSQL через переменные окружения или локальный файл db.properties.
 * Реальные учетные данные в исходном коде и репозитории не хранятся.
 */
public class DatabaseConfig {
    private static final String DEFAULT_URL = "jdbc:postgresql://localhost:5432/driving_simulator";
    private static final String DEFAULT_USER = "sim_user";

    private final String url;
    private final String user;
    private final String password;

    public DatabaseConfig(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    public static DatabaseConfig load() {
        Properties fileProps = loadPropertiesFile();

        String url = firstNonBlank(
                System.getenv("DB_URL"),
                fileProps.getProperty("db.url"),
                DEFAULT_URL
        );
        String user = firstNonBlank(
                System.getenv("DB_USER"),
                fileProps.getProperty("db.user"),
                DEFAULT_USER
        );
        String password = firstNonBlank(
                System.getenv("DB_PASSWORD"),
                System.getenv("PGPASSWORD"),
                fileProps.getProperty("db.password")
        );

        if (password == null || password.isEmpty()) {
            throw new IllegalStateException(
                    "Не задан пароль подключения к PostgreSQL. " +
                    "Установите переменную окружения DB_PASSWORD (или PGPASSWORD), " +
                    "либо создайте локальный файл db.properties по шаблону db.properties.example."
            );
        }
        return new DatabaseConfig(url, user, password);
    }

    public Connection openConnection() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    public String getUrl() { return url; }
    public String getUser() { return user; }

    private static Properties loadPropertiesFile() {
        Properties props = new Properties();
        String[] candidates = {
                "db.properties",
                "src/java/db.properties",
                "../db.properties",
                "../../src/java/db.properties"
        };
        for (String path : candidates) {
            File f = new File(path);
            if (f.isFile()) {
                try (FileInputStream fis = new FileInputStream(f);
                     InputStreamReader reader = new InputStreamReader(fis, StandardCharsets.UTF_8)) {
                    props.load(reader);
                    return props;
                } catch (IOException ignored) {
                    // Переходим к следующему кандидату или переменным окружения
                }
            }
        }
        return props;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }
}
