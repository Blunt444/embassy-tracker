package com.example;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.sun.net.httpserver.HttpServer;

import io.github.cdimascio.dotenv.Dotenv;

public class Main {

    private static final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final Pattern pricePattern = Pattern.compile("([\\d,]+) stamps?");

    public static void main(String[] args) throws IOException, InterruptedException {

        Dotenv dotenv = Dotenv.configure().ignoreIfMissing().load();
        String dbUrl = dotenv.get("DB_URL");
        String webhook = dotenv.get("SLACK_WEBHOOK_URL");
        String authJsonEnv = dotenv.get("AUTH_JSON");
        String renderExternalUrl = dotenv.get("RENDER_EXTERNAL_URL");
        boolean isRender = "true".equalsIgnoreCase(dotenv.get("RENDER"));

        int port = 10000;
        String portEnv = dotenv.get("PORT");

        if (portEnv != null && !portEnv.isBlank()) {
            port = Integer.parseInt(portEnv.trim());
        }

        startHealthServer(port);
        System.out.println("Health server listening on port " + port);

        if (renderExternalUrl != null && !renderExternalUrl.isBlank()) {
            startRandomPinger(renderExternalUrl + "/health");
        }

        if (authJsonEnv != null && !authJsonEnv.isBlank()) {
            Files.writeString(Paths.get("auth.json"), authJsonEnv);
        }

        String checkStatement = "SELECT * FROM items WHERE name = ? and region = ?";
        String insertStatement = "INSERT INTO items (name,price,image,region,last_checked) VALUES (?,?,?,?,?)";
        String updatePriceStatement = "UPDATE items SET price = ? WHERE name = ? AND region = ?";
        String updateLastCheckedStatement = "UPDATE items SET last_checked = ? WHERE name = ? AND region = ?";
        String updateImageStatement = "UPDATE items SET image = ? WHERE name = ? AND region = ?";
        String lastCheckedNoUpdateStatement = "SELECT * FROM items WHERE region = ? AND last_checked IS DISTINCT FROM ?";
        String deleteCardStatement = "DELETE FROM items WHERE name = ? AND region = ?";

        while (true) {
            try (Playwright playwright = Playwright.create();
                    Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(isRender)
                            .setArgs(List.of(
                                    "--no-sandbox",
                                    "--disable-dev-shm-usage",
                                    "--disable-gpu",
                                    "--disable-extensions",
                                    "--disable-background-networking",
                                    "--disable-default-apps",
                                    "--disable-sync",
                                    "--mute-audio",
                                    "--no-first-run",
                                    "--blink-settings=imagesEnabled=false",
                                    "--js-flags=--max-old-space-size=64")));) {

                Browser.NewContextOptions options = new Browser.NewContextOptions();

                if (Files.exists(Paths.get("auth.json"))) {
                    options.setStorageStatePath(Paths.get("auth.json"));
                }

                try (BrowserContext context = browser.newContext(options);
                        Connection connection = DriverManager.getConnection(dbUrl);) {

                    context.route("**/*", route -> {
                        String type = route.request().resourceType();
                        if ("image".equals(type) || "font".equals(type) || "media".equals(type)) {
                            route.abort();
                        } else {
                            route.resume();
                        }
                    });

                    Page page = context.newPage();
                    page.navigate("https://embassy.hackclub.com/me/shop");

                    if (!isRender) {
                        System.out.println("Sign In");
                        page.waitForURL((CurrentURL) -> {
                            return CurrentURL.startsWith("https://embassy.hackclub.com/me/shop");
                        }, new Page.WaitForURLOptions().setTimeout(500000));

                        System.out.println("Signed In");
                        System.out.println(page.url() + "  " + page.title());
                    }

                    page.context()
                            .storageState(new BrowserContext.StorageStateOptions().setPath(Paths.get("auth.json")));

                    if (!page.url().startsWith("https://embassy.hackclub.com/me/shop")) {
                        System.out.println("Not on shop page " + page.url());
                        break;
                    }

                    Locator cards = page.locator("button[data-slot='dialog-trigger'][aria-label*=' stamp']");
                    cards.first().waitFor();

                    int previousCount = 0;
                    while (true) {
                        cards.last().scrollIntoViewIfNeeded();
                        page.evaluate("window.scrollTo(0, document.body.scrollHeight)");
                        page.waitForTimeout(2500);

                        int currentCount = cards.count();
                        if (currentCount == previousCount) {
                            break;
                        }
                        previousCount = currentCount;
                    }

                    long currentMs = Instant.now().toEpochMilli();
                    List<Locator> allCards = cards.all();
                    System.out.println("Cards found in " + currentMs + " is " + allCards.size());

                    try (PreparedStatement select = connection.prepareStatement(checkStatement);
                            PreparedStatement insert = connection.prepareStatement(insertStatement);
                            PreparedStatement updatePrice = connection.prepareStatement(updatePriceStatement);
                            PreparedStatement updateImage = connection.prepareStatement(updateImageStatement);
                            PreparedStatement lastCheckedNoUpdate = connection
                                    .prepareStatement(lastCheckedNoUpdateStatement);
                            PreparedStatement deleteCard = connection.prepareStatement(deleteCardStatement);
                            PreparedStatement updateLastChecked = connection
                                    .prepareStatement(updateLastCheckedStatement)) {
                        for (Locator card : allCards) {
                            String label = card.getAttribute("aria-label");
                            String name = card.locator("span.leading-tight").innerText();

                            Matcher matcher = pricePattern.matcher(label);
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

                                    if (!imageKey(image).equals(imageKey(storedImage))) {
                                        System.out.println("Image changed");

                                        updateImage.setString(1, image);
                                        updateImage.setString(2, name);
                                        updateImage.setString(3, "India");

                                        updateImage.executeUpdate();

                                        isImageUpdated = true;
                                    }

                                    if (isPriceUpdated && isImageUpdated) {
                                        System.out.println("Both price and image updated");
                                        Record record = new Record(name, price, "India", image, false, storedPrice,
                                                storedImage, false);
                                        sendToSlack(webhook, record);
                                    } else if (isPriceUpdated) {
                                        System.out.println("Price alone updated");
                                        Record record = new Record(name, price, "India", image, false, storedPrice,
                                                null,
                                                false);
                                        sendToSlack(webhook, record);
                                    } else if (isImageUpdated) {
                                        System.out.println("Image alone updated");
                                        Record record = new Record(name, price, "India", image, false, null,
                                                storedImage,
                                                false);
                                        sendToSlack(webhook, record);
                                    } else {
                                        System.out.println("No update observed for " + name);
                                    }

                                    updateLastChecked.setLong(1, currentMs);
                                    updateLastChecked.setString(2, name);
                                    updateLastChecked.setString(3, "India");

                                    updateLastChecked.execute();

                                } else {

                                    System.out.println("New item is added");

                                    insert.setString(1, name);
                                    insert.setInt(2, price);
                                    insert.setString(3, image);
                                    insert.setString(4, "India");
                                    insert.setLong(5, currentMs);

                                    insert.executeUpdate();

                                    Record record = new Record(name, price, "India", image, true, null, null, false);
                                    sendToSlack(webhook, record);
                                }
                            }
                        }

                        lastCheckedNoUpdate.setString(1, "India");
                        lastCheckedNoUpdate.setLong(2, currentMs);

                        try (ResultSet result = lastCheckedNoUpdate.executeQuery()) {
                            while (result.next()) {
                                Record record = new Record(result.getString("name"), result.getInt("price"),
                                        result.getString("region"), result.getString("image"), false, null, null, true);
                                sendToSlack(webhook, record);

                                deleteCard.setString(1, result.getString("name"));
                                deleteCard.setString(2, "India");

                                deleteCard.execute();
                            }
                        }
                    }
                }
            } catch (Exception e) {
                System.out.println("Error: " + e.getMessage());
            }

            System.out.println("Waiting for timeout");
            Thread.sleep(300000);
        }

        System.exit(1);
    }

    private static void startHealthServer(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

        server.createContext("/", exchange -> {
            byte[] bytes = "ok".getBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        server.start();
    }

    private static void startRandomPinger(String url) {
        Thread t = new Thread(() -> {
            Random random = new Random();

            while (true) {
                try {
                    int pings = 2 + random.nextInt(2);
                    int slotMs = 60_000 / pings;

                    for (int ping = 0; ping < pings; ping++) {
                        int delay = random.nextInt(slotMs);
                        Thread.sleep(delay);

                        HttpRequest req = HttpRequest.newBuilder().uri(URI.create(url)).GET().build();
                        HttpResponse<Void> res = client.send(req, HttpResponse.BodyHandlers.discarding());
                        System.out.println("Health Ping: " + res.statusCode());

                        Thread.sleep(slotMs - delay);
                    }

                } catch (Exception e) {
                    System.out.println("Ping failed: " + e.getMessage());
                }
            }
        });

        t.setDaemon(true);
        t.start();
    }

    private static String imageKey(String link) {
        String query = URI.create(link).getRawQuery();

        if (query != null) {
            for (String part : query.split("&")) {
                if (part.startsWith("url=")) {
                    return part.substring(4);
                }
            }
        }

        return link;
    }

    public static void sendToSlack(String webhook, Record record) throws IOException, InterruptedException {
        String text = record.getUpdate();

        Map<String, Object> words = Map.of("type", "mrkdwn", "text", text);
        Map<String, Object> statusWords = Map.of("type", "mrkdwn", "text", record.getStatus());

        Map<String, Object> statusBlock = Map.of("type", "section", "text", statusWords);
        Map<String, Object> textBlock = Map.of("type", "section", "text", words);
        Map<String, Object> imageBlock = Map.of("type", "image", "image_url", record.getImage(), "alt_text",
                "Item Image");
        Map<String, Object> divider = Map.of("type", "divider");

        Map<String, Object> body = Map.of("text", record.getStatus() + text, "blocks",
                List.of(divider, statusBlock, divider, textBlock, imageBlock));

        String json = mapper.writeValueAsString(body);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(webhook)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        System.out.println(response.statusCode() + " " + response.body());
    }

    public static class Record {

        private String name;
        private Integer price;
        private String region;
        private String image;
        private boolean isNewItem = false;
        private boolean isDeleted = false;
        private Integer oldPrice;
        private String oldImage;

        Record(String name, Integer price, String region, String image, boolean isNewItem, Integer oldPrice,
                String oldImage, boolean isDeleted) {
            this.name = name;
            this.price = price;
            this.region = region;
            this.image = image;
            this.isNewItem = isNewItem;
            this.oldPrice = oldPrice;
            this.oldImage = oldImage;
            this.isDeleted = isDeleted;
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
            } else if (isDeleted) {
                return ":ghost-trash: *Item Deleted!*\n";
            } else {
                return ":pencil2: *ITEM UPDATE*\n";
            }
        }
    }
}