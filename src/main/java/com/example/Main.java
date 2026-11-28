package com.example;

import java.io.IOException;
import java.nio.file.Paths;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;

public class Main {

    public static void main(String[] args) throws IOException {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(false));
            Page page = browser.newPage();
            page.navigate("https://embassy.hackclub.com/me/shop");

            System.out.println("Sign In");

            page.waitForURL((CurrentURL) -> {
                return CurrentURL.startsWith("https://embassy.hackclub.com/me/shop");
            }, new Page.WaitForURLOptions().setTimeout(500000));

            System.out.println("Signed In");
            System.out.println(page.url() + "  " + page.title());

            page.context().storageState(new BrowserContext.StorageStateOptions().setPath(Paths.get("auth.json")));

            System.out.println("Press enter to close");
            System.in.read();
        }
    }
}
