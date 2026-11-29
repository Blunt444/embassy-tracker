package com.example;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;

import io.github.cdimascio.dotenv.Dotenv;

public class Main {

    public static void main(String[] args) throws IOException, InterruptedException {

        Dotenv dotenv = Dotenv.configure().ignoreIfMissing().load();
        String dbUrl = dotenv.get("DB_URL");
        String webhook = dotenv.get("SLACK_WEBHOOK_URL");

        try (Playwright playwright = Playwright.create(); Connection connection = DriverManager.getConnection(dbUrl);) {

            Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(false));

            Browser.NewContextOptions options = new Browser.NewContextOptions();

            if (Files.exists(Paths.get("auth.json"))) {
                options.setStorageStatePath(Paths.get("auth.json"));
            }

            BrowserContext context = browser.newContext(options);
            Page page = context.newPage();

            page.navigate("https://embassy.hackclub.com/me/shop");

            System.out.println("Sign In");

            page.waitForURL((CurrentURL) -> {
                return CurrentURL.startsWith("https://embassy.hackclub.com/me/shop");
            }, new Page.WaitForURLOptions().setTimeout(500000));

            System.out.println("Signed In");
            System.out.println(page.url() + "  " + page.title());

            page.context().storageState(new BrowserContext.StorageStateOptions().setPath(Paths.get("auth.json")));

            String checkStatement = "SELECT * FROM items WHERE name = ? and region = ?";
            String insertStatement = "INSERT INTO items (name,price,image,region) VALUES (?,?,?,?)";
            String updatePriceStatement = "UPDATE items SET price = ? WHERE name = ? AND region = ?";
            String updateImageStatement = "UPDATE items SET image = ? WHERE name = ? AND region = ?";

            while (true) {

                page.reload();

                if (!page.url().startsWith("https://embassy.hackclub.com/me/shop")) {
                    break;
                }

                Locator cards = page.locator("button[data-slot='dialog-trigger'][aria-label*=' stamp']");
                cards.first().waitFor();

                try (PreparedStatement select = connection.prepareStatement(checkStatement); PreparedStatement insert = connection.prepareStatement(insertStatement); PreparedStatement updatePrice = connection.prepareStatement(updatePriceStatement); PreparedStatement updateImage = connection.prepareStatement(updateImageStatement)) {
                    for (Locator card : cards.all()) {
                        String label = card.getAttribute("aria-label");
                        String name = card.locator("span.leading-tight").innerText();

                        Matcher matcher = Pattern.compile("([\\d,]+) stamps?").matcher(label);
                        int price = -1;

                        if (matcher.find()) {
                            price = Integer.parseInt(matcher.group(1));
                        }

                        String src = card.locator("img").getAttribute("src");
                        String image = URI.create(page.url()).resolve(src).toString();

                        select.setString(1, name);
                        select.setString(2, "India");

                        try (ResultSet result = select.executeQuery()) {
                            if (result.next()) {
                                int storedPrice = result.getInt("price");
                                String storedImage = result.getString("image");

                                boolean isPriceUpdated = false;
                                boolean isImageUpdated = false;

                                if (price != storedPrice) {
                                    System.out.println("New price : " + price + ", Old price: " + storedPrice);

                                    updatePrice.setInt(1, price);
                                    updatePrice.setString(2, name);
                                    updatePrice.setString(3, "India");

                                    updatePrice.executeUpdate();

                                    isPriceUpdated = true;
                                }

                                if (!image.equals(storedImage)) {
                                    System.out.println("Image changed");

                                    updateImage.setString(1, image);
                                    updateImage.setString(2, name);
                                    updateImage.setString(3, "India");

                                    updateImage.executeUpdate();

                                    isImageUpdated = true;
                                }

                                if (isPriceUpdated && isImageUpdated) {
                                    System.out.println("Both price and image updated");
                                    Record record = new Record(name, price, "India", image, false, storedPrice, storedImage);
                                    sendToSlack(webhook, record);
                                } else if (isPriceUpdated) {
                                    System.out.println("Price alone updated");
                                    Record record = new Record(name, price, "India", image, false, storedPrice, null);
                                    sendToSlack(webhook, record);
                                } else if (isImageUpdated) {
                                    System.out.println("Image alone updated");
                                    Record record = new Record(name, price, "India", image, false, null, storedImage);
                                    sendToSlack(webhook, record);
                                } else {
                                    System.out.println("No update observed for " + name);
                                }

                            } else {

                                System.out.println("New item is added");

                                insert.setString(1, name);
                                insert.setInt(2, price);
                                insert.setString(3, image);
                                insert.setString(4, "India");

                                insert.executeUpdate();

                                Record record = new Record(name, price, "India", image, true, null, null);
                                sendToSlack(webhook, record);
                            }
                        }
                    }
                }
                System.out.println("Waiting for timeout");
                page.waitForTimeout(300000);
            }

            // System.out.println("Press enter to close");
            // System.in.read();
        } catch (SQLException e) {
            System.out.println("Database connection error + " + e.getMessage());
        }
    }

    public static void sendToSlack(String webhook, Record record) throws IOException, InterruptedException {
        String text = record.getUpdate();

        Map<String, Object> words = Map.of("type", "mrkdwn", "text", text);
        Map<String, Object> statusWords = Map.of("type", "mrkdwn", "text", record.getStatus());

        Map<String, Object> statusBlock = Map.of("type", "section", "text", statusWords);
        Map<String, Object> textBlock = Map.of("type", "section", "text", words);
        Map<String, Object> imageBlock = Map.of("type", "image", "image_url", record.getImage(), "alt_text", "Item Image");
        Map<String, Object> divider = Map.of("type", "divider");

        Map<String, Object> body = Map.of("text", text, "blocks", List.of(divider, statusBlock, divider, textBlock, imageBlock));

        String json = new ObjectMapper().writeValueAsString(body);

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(webhook)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        System.out.println(response.statusCode() + " " + response.body());
    }

    public static class Record {

        private String name;
        private Integer price;
        private String region;
        private String image;
        private boolean isNewItem = false;
        private Integer oldPrice;
        private String oldImage;

        Record(String name, Integer price, String region, String image, boolean isNewItem, Integer oldPrice, String oldImage) {
            this.name = name;
            this.price = price;
            this.region = region;
            this.image = image;
            this.isNewItem = isNewItem;
            this.oldPrice = oldPrice;
            this.oldImage = oldImage;
        }

        public String getUpdate() {
            StringBuilder sb = new StringBuilder();

            sb.append("*" + name + "*\n");

            if (oldPrice != null) {
                sb.append("Price: ~" + oldPrice + "~ -> *" + price + "* stamps\n");
            } else {
                sb.append("Price: *" + price + "* stamps\n");
            }

            sb.append("Region: *" + region + "*\n");

            if (oldImage != null) {
                sb.append("Image Updated");
            }

            return sb.toString();
        }

        public String getImage() {
            return image;
        }

        public String getStatus() {
            if (isNewItem) {
                return ":new: *NEW ITEM ADDED!*\n";
            } else {
                return ":pencil2: *ITEM UPDATE*\n";
            }
        }
    }
}
