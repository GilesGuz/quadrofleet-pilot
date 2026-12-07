package com.quadrofleet.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.quadrofleet.helper.HealthMonitor;
import com.quadrofleet.model.map.MapPointList;
import com.quadrofleet.service.FlightConfigService;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.handler.AbstractHandler;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class MainHandler extends AbstractHandler {

    private static byte[] loadResource(String path) throws IOException {
        // Resources are packaged under src/main/resources
        try (InputStream in = MainHandler.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("Resource not found: " + path);
            }
            return in.readAllBytes();
        }
    }

    private static void writeBytes(HttpServletResponse response, int status, String contentType, byte[] bytes) throws IOException {
        response.setStatus(status);
        response.setContentType(contentType);
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }

    private static void writeText(HttpServletResponse response, int status, String contentType, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        writeBytes(response, status, contentType + "; charset=utf-8", bytes);
    }

    private static String readRequestBody(HttpServletRequest request) throws IOException {
        return new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    @Override
    public void handle(String target, Request baseRequest, HttpServletRequest request, HttpServletResponse response)
            throws IOException, ServletException {

        String path = request.getRequestURI();
        try {
            switch (path) {
                case "/":
                    writeBytes(response, HttpStatus.OK_200, "text/html", loadResource("web/map.html"));
                    baseRequest.setHandled(true);
                    return;

                case "/telemetry": {
                    String data;
                    try {
                        data = FlightConfigService.getInstance().getJSONFlightStatus();
                    } catch (JsonProcessingException e) {
                        data = "{\"error\":\"JsonProcessingException\",\"message\":\"" + e.getMessage() + "\"}";
                    }
                    writeText(response, HttpStatus.OK_200, "application/json", data);
                    baseRequest.setHandled(true);
                    return;
                }

                case "/health":
                    writeText(response, HttpStatus.OK_200, "application/json", HealthMonitor.toJson());
                    baseRequest.setHandled(true);
                    return;

                case "/map-points": {
                    // Accept JSON body with MapPointList and update config
                    try {
                        String body = readRequestBody(request);
                        MapPointList mapPoint = FlightConfigService.getInstance()
                                .getObjectMapper()
                                .readValue(body, MapPointList.class);

                        FlightConfigService.getInstance().getFlightConfig().getMapPoints().clear();
                        FlightConfigService.getInstance().getFlightConfig().getMapPoints().addAll(mapPoint.getPoints());

                        writeText(response, HttpStatus.OK_200, "application/json", "{\"status\":\"OK\"}");
                    } catch (Exception e) {
                        writeText(response, HttpStatus.BAD_REQUEST_400, "application/json",
                                "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage().replace("\"", "'") + "\"}");
                    }
                    baseRequest.setHandled(true);
                    return;
                }

                case "/img/favicon.ico":
                    writeBytes(response, HttpStatus.OK_200, "image/x-icon", loadResource("web/favicon.ico"));
                    baseRequest.setHandled(true);
                    return;

                case "/img/drone-icon.png":
                    writeBytes(response, HttpStatus.OK_200, "image/png", loadResource("web/img/drone-icon.png"));
                    baseRequest.setHandled(true);
                    return;

                case "/img/target-icon.png":
                    writeBytes(response, HttpStatus.OK_200, "image/png", loadResource("web/img/target-icon.png"));
                    baseRequest.setHandled(true);
                    return;

                case "/img/home-icon.png":
                    writeBytes(response, HttpStatus.OK_200, "image/png", loadResource("web/img/home-icon.png"));
                    baseRequest.setHandled(true);
                    return;

                case "/css/style.css":
                    writeBytes(response, HttpStatus.OK_200, "text/css", loadResource("web/css/style.css"));
                    baseRequest.setHandled(true);
                    return;

                case "/js/script.js":
                    writeBytes(response, HttpStatus.OK_200, "text/javascript", loadResource("web/js/script.js"));
                    baseRequest.setHandled(true);
                    return;

                default:
                    response.setStatus(HttpStatus.NOT_FOUND_404);
                    baseRequest.setHandled(true);
            }
        } catch (IOException e) {
            // Resource missing or IO issue
            writeText(response, HttpStatus.INTERNAL_SERVER_ERROR_500, "application/json",
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage().replace("\"", "'") + "\"}");
            baseRequest.setHandled(true);
        }
    }
}
