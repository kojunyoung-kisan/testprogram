package com.example.kcmsticketocr;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.opencsv.CSVWriter;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.stream.Collectors;

public class App {

    // --- Configuration ---
    private static final String IMAGE_DIRECTORY = "D:\\SoftCount\\ftp\\home\\archive\\temp\\images\\re-sent";
    private static final double CONFIDENCE_THRESHOLD = 0.90;
    private static final List<String> IMAGE_EXTENSIONS = Arrays.asList(".jpg", ".jpeg", ".png", ".bmp");
    private static final String FAILURE_CSV_PATH = "failures.csv";
    private static final String[] FAILURE_CSV_HEADER = {"GameDate", "Serial", "Price"};
    private static final String[] SUCCESS_CSV_HEADER = {"Serial", "Price"};

    private static final OkHttpClient client = new OkHttpClient();

    public static void main(String[] args) {
        String jarDir = getJarDirectory();
        if (jarDir == null) {
            System.err.println("Could not determine the application's running directory. Cannot proceed.");
            return;
        }

        // Load configuration
        Properties config = loadConfig(jarDir);
        if (config == null) {
            System.err.println("Configuration file 'config.properties' not found or failed to load in " + jarDir);
            return;
        }

        // Construct URLs from config
        final String SERVER_URL = String.format("http://%s:%s/api/v1/ocr",
                config.getProperty("ocr.server.ip"),
                config.getProperty("ocr.server.port"));

        final String DB_URL = String.format("jdbc:mariadb://%s:%s/%s",
                config.getProperty("db.server.ip"),
                config.getProperty("db.server.port"),
                config.getProperty("db.name"));

        final String DB_USER = config.getProperty("db.user");
        final String DB_PASSWORD = config.getProperty("db.password");


        String serialFilePath = Paths.get(jarDir, "serial.txt").toString();
        Set<String> serialsToProcess = readSerials(serialFilePath);

        List<File> allImageFiles = listImageFiles(IMAGE_DIRECTORY);
        List<File> filesToProcess;

        if (serialsToProcess.isEmpty()) {
            System.out.println("serial.txt is empty or not found. Processing all images.");
            filesToProcess = allImageFiles;
        } else {
            System.out.println("Found " + serialsToProcess.size() + " serials in serial.txt. Filtering images...");
            filesToProcess = allImageFiles.stream()
                    .filter(file -> serialsToProcess.contains(getFileNameWithoutExtension(file)))
                    .collect(Collectors.toList());
        }

        if (filesToProcess.isEmpty()) {
            System.out.println("No image files found to process after filtering.");
            return;
        }

        System.out.println("Found " + filesToProcess.size() + " image files to process.");

        Connection dbConnection = null;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd"); // For formatting gameDate

        try {
            System.out.println("Connecting to database...");
            dbConnection = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
            System.out.println("Database connection established.");

            for (File imageFile : filesToProcess) {
                String serial = getFileNameWithoutExtension(imageFile);
                String filePath = imageFile.getAbsolutePath();
                String currentFormattedGameDate = ""; // Default empty

                System.out.println("--------------------------------------------------");
                System.out.println("Processing: " + filePath);

                java.sql.Date gameDate = getGameDateForSerial(dbConnection, serial);
                if (gameDate == null) {
                    System.err.println("Could not find game_date in DB for serial: " + serial);
                    appendToCsv(FAILURE_CSV_PATH, FAILURE_CSV_HEADER, new String[]{"", serial, ""});
                    continue;
                }

                Calendar c = Calendar.getInstance();
                c.setTime(gameDate);
                c.add(Calendar.DATE, 1);
                gameDate = new java.sql.Date(c.getTimeInMillis());

                currentFormattedGameDate = sdf.format(gameDate);
                System.out.println("Found adjusted game_date: " + currentFormattedGameDate);

                try {
                    String encodedImagePath = URLEncoder.encode(filePath, StandardCharsets.UTF_8.toString());
                    String requestUrl = SERVER_URL + "?image_path=" + encodedImagePath;
                    Request request = new Request.Builder().url(requestUrl).get().build();

                    try (Response response = client.newCall(request).execute()) {
                        String responseBody = response.body().string();
                        System.out.println("OCR Response: " + responseBody);

                        if (!response.isSuccessful()) {
                            System.err.println("HttpRequestFailed: " + response.code());
                            appendToCsv(FAILURE_CSV_PATH, FAILURE_CSV_HEADER, new String[]{currentFormattedGameDate, serial, ""});
                        } else {
                            processAndWriteResult(responseBody, gameDate, filePath, serial);
                        }
                    }
                } catch (IOException e) {
                    System.err.println("An error occurred during OCR request for " + filePath + ": " + e.getMessage());
                    appendToCsv(FAILURE_CSV_PATH, FAILURE_CSV_HEADER, new String[]{currentFormattedGameDate, serial, ""});
                }
            }
        } catch (SQLException e) {
            System.err.println("Database connection failed. Cannot proceed. " + e.getMessage());
            e.printStackTrace();
        } finally {
            if (dbConnection != null) {
                try {
                    dbConnection.close();
                    System.out.println("Database connection closed.");
                } catch (SQLException e) {
                    e.printStackTrace();
                }
            }
        }
        System.out.println("--------------------------------------------------");
        System.out.println("Processing complete.");
    }
    
    private static Properties loadConfig(String jarDir) {
        Properties config = new Properties();
        File configFile = new File(jarDir, "config.properties");

        if (!configFile.exists()) {
            return null;
        }

        try (FileInputStream fis = new FileInputStream(configFile)) {
            config.load(fis);
            return config;
        } catch (IOException e) {
            e.printStackTrace();
            return null;
        }
    }

    private static void processAndWriteResult(String responseBody, java.sql.Date gameDate, String originalFilePath, String serial) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd");
        String formattedGameDate = sdf.format(gameDate);
        String successCsvPath = formattedGameDate + ".csv";
        String price = "";

        try {
            JsonObject jsonObject = JsonParser.parseString(responseBody).getAsJsonObject();
            boolean isSuccess = jsonObject.has("success") && jsonObject.get("success").getAsBoolean();

            if (jsonObject.has("data") && !jsonObject.get("data").isJsonNull()) {
                JsonObject dataObject = jsonObject.getAsJsonObject("data");
                if (dataObject.has("price") && !dataObject.get("price").isJsonNull()) {
                    price = dataObject.get("price").getAsString();
                    // Remove '$' symbol from price
                    if (price.startsWith("$")) {
                        price = price.substring(1);
                    }
                }
            }

            if (!isSuccess) {
                appendToCsv(FAILURE_CSV_PATH, FAILURE_CSV_HEADER, new String[]{formattedGameDate, serial, price});
                return;
            }

            if (!jsonObject.has("data") || jsonObject.get("data").isJsonNull()) {
                appendToCsv(FAILURE_CSV_PATH, FAILURE_CSV_HEADER, new String[]{formattedGameDate, serial, price});
                return;
            }

            JsonObject dataObject = jsonObject.getAsJsonObject("data");
            double confidence = dataObject.get("confidence").getAsDouble();

            if (confidence > CONFIDENCE_THRESHOLD) {
                appendToCsv(successCsvPath, SUCCESS_CSV_HEADER, new String[]{serial, price});
                System.out.println("SUCCESS: Appended serial " + serial + " with price " + price + " to " + successCsvPath);
            } else {
                appendToCsv(FAILURE_CSV_PATH, FAILURE_CSV_HEADER, new String[]{formattedGameDate, serial, price});
            }
        } catch (Exception e) {
            appendToCsv(FAILURE_CSV_PATH, FAILURE_CSV_HEADER, new String[]{formattedGameDate, serial, price});
        }
    }

    private static synchronized void appendToCsv(String filePath, String[] header, String[] dataLine) {
        File file = new File(filePath);
        try (CSVWriter writer = new CSVWriter(new FileWriter(file, true))) {
            if (!file.exists() || file.length() == 0) {
                writer.writeNext(header);
            }
            writer.writeNext(dataLine);
        } catch (IOException e) {
            System.err.println("CRITICAL: Error writing to CSV file " + filePath + ": " + e.getMessage());
        }
    }

    private static java.sql.Date getGameDateForSerial(Connection conn, String serial) {
        String sql = "SELECT p.game_date FROM count_batch cb " +
                     "INNER JOIN count_batch_ticket cbt ON cb.count_id = cbt.count_id " +
                     "INNER JOIN prep p ON p.prep_id = cb.prep_id " +
                     "WHERE cbt.serial = ?";
        try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, serial);
            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getDate("game_date");
                }
            }
        } catch (SQLException e) {
            System.err.println("Error querying database for serial " + serial + ": " + e.getMessage());
        }
        return null;
    }

    private static String getJarDirectory() {
        try {
            File jarFile = new File(App.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (jarFile.isFile()) {
                return jarFile.getParent();
            } else {
                return Paths.get(".").toAbsolutePath().normalize().toString();
            }
        } catch (URISyntaxException e) {
            e.printStackTrace();
            return null;
        }
    }

    private static Set<String> readSerials(String serialFilePath) {
        if (!Files.exists(Paths.get(serialFilePath))) {
            return Collections.emptySet();
        }
        try {
            return new HashSet<>(Files.readAllLines(Paths.get(serialFilePath), StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.err.println("Error reading serial.txt file: " + e.getMessage());
            return Collections.emptySet();
        }
    }

    private static String getFileNameWithoutExtension(File file) {
        String name = file.getName();
        int lastIndexOf = name.lastIndexOf(".");
        if (lastIndexOf == -1) {
            return name;
        }
        return name.substring(0, lastIndexOf);
    }

    private static List<File> listImageFiles(String directoryPath) {
        File dir = new File(directoryPath);
        File[] files = dir.listFiles();
        if (files == null) {
            System.err.println("Directory does not exist or is not a directory: " + directoryPath);
            return new ArrayList<>();
        }
        return Arrays.stream(files)
                .filter(file -> file.isFile() && IMAGE_EXTENSIONS.stream().anyMatch(ext -> file.getName().toLowerCase().endsWith(ext)))
                .collect(Collectors.toList());
    }
}
