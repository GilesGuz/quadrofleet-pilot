package com.quadrofleet.service;

import com.quadrofleet.helper.GamepadHelper;
import io.github.libsdl4j.api.event.SDL_Event;
import io.github.libsdl4j.api.event.events.SDL_JoyAxisEvent;
import io.github.libsdl4j.api.gamecontroller.SDL_GameController;
import io.github.libsdl4j.api.joystick.SDL_Joystick;
import io.github.libsdl4j.api.joystick.SDL_JoystickID;

import java.util.logging.Logger;

import static io.github.libsdl4j.api.Sdl.SDL_Init;
import static io.github.libsdl4j.api.Sdl.SDL_Quit;
import static io.github.libsdl4j.api.SdlSubSystemConst.SDL_INIT_EVERYTHING;
import static io.github.libsdl4j.api.error.SdlError.SDL_GetError;
import static io.github.libsdl4j.api.event.SDL_EventType.*;
import static io.github.libsdl4j.api.event.SdlEvents.SDL_PollEvent;
import static io.github.libsdl4j.api.gamecontroller.SdlGamecontroller.SDL_GameControllerName;
import static io.github.libsdl4j.api.gamecontroller.SdlGamecontroller.SDL_GameControllerOpen;
import static io.github.libsdl4j.api.hints.SdlHints.SDL_SetHint;
import static io.github.libsdl4j.api.joystick.SdlJoystick.*;

public class GamepadService {

    private final Logger logger = Logger.getLogger(GamepadService.class.getName());
    private final Thread THREAD;
    private volatile boolean running = false;
    
    private boolean isControllerConnected = false;

    public GamepadService() {
        THREAD = new Thread(this::SDLInitialization);
    }

    public void start() {
        if (running) return;
        running = true;
        THREAD.start();
    }

    public void stop() {
        running = false;
        if (THREAD != null && THREAD.isAlive()) {
            THREAD.interrupt();
        }
    }

    private void SDLInitialization() {
        int result = SDL_Init(SDL_INIT_EVERYTHING);

        if (result != 0) {
            System.out.println("Unable to initialize SDL: " + SDL_GetError());
            return;
        }

        SDL_SetHint("SDL_JOYSTICK_ALLOW_BACKGROUND_EVENTS", "1");

        SDL_GameController sdlGameController = null;
        SDL_Joystick sdlJoyStick = null;
        SDL_Event evt = new SDL_Event();

        // Check for existing joysticks at startup
        checkConnectedJoysticks();

        while (running && ConfigService.getInstance().isRunSDLEventLoop()) {
            
            // If no controller is connected, apply failsafe values constantly
            if (!isControllerConnected) {
                FlightConfigService.getInstance().getFlightConfig().setFailsafeValues();
            }

            while (SDL_PollEvent(evt) != 0) {
                switch (evt.type) {
                    case SDL_CONTROLLERDEVICEADDED:
                        // Attempt to open the controller
                        if (sdlJoyStick == null) {
                            sdlGameController = SDL_GameControllerOpen(evt.jdevice.which);
                            if (sdlGameController != null) {
                                System.out.println("Gamepad connected: " + SDL_GameControllerName(sdlGameController));
                                isControllerConnected = true;
                            }
                        }
                        break;

                    case SDL_CONTROLLERDEVICEREMOVED:
                        if (sdlGameController != null) {
                            System.out.println("Gamepad disconnected");
                            sdlGameController = null;
                            isControllerConnected = false;
                        }
                        break;

                    case SDL_JOYDEVICEADDED:
                        // Fallback to Joystick API if GameController API fails or for raw access
                        if (sdlJoyStick == null) {
                            sdlJoyStick = SDL_JoystickOpen(evt.jdevice.which);
                            if (sdlJoyStick != null) {
                                System.out.println("Joystick connected: " + SDL_JoystickName(sdlJoyStick));
                                isControllerConnected = true;
                            }
                        }
                        break;

                    case SDL_JOYDEVICEREMOVED:
                        if (sdlJoyStick != null) {
                            // Check if the removed device matches our open joystick
                            // (In simple single-joystick scenarios, we just reset)
                            System.out.println("Joystick disconnected");
                            sdlJoyStick = null;
                            isControllerConnected = false;
                        }
                        break;

                    case SDL_JOYAXISMOTION:
                        if (evt.jaxis.which.equals(new SDL_JoystickID(0)) || isControllerConnected) {
                            updateGamepadSticks(evt.jaxis);
                        }
                        break;
                }
            }

            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                running = false;
                break;
            }
        }
        SDL_Quit();
    }
    
    private void checkConnectedJoysticks() {
        // Helper to check if anything is plugged in at start
        int numJoysticks = io.github.libsdl4j.api.joystick.SdlJoystick.SDL_NumJoysticks();
        if (numJoysticks > 0) {
            // We trigger the event loop to handle the opening, 
            // or we could manually open here, but SDL_PollEvent usually handles init events.
        } else {
            isControllerConnected = false;
        }
    }

    private void updateGamepadSticks(SDL_JoyAxisEvent event) {
        // Convert -32768..32767 to -1.0..1.0
        double val = GamepadHelper.convertShortToDouble(event.value);

        if (event.axis == 0) {
            FlightConfigService.getInstance().getFlightConfig().setRoll(val);
        } else if (event.axis == 1) {
            FlightConfigService.getInstance().getFlightConfig().setPitch(-val); // Inverted
        } else if (event.axis == 3) {
            FlightConfigService.getInstance().getFlightConfig().setYaw(val);
        } else if (event.axis == 2) {
            FlightConfigService.getInstance().getFlightConfig().setThrottle(val);
        } 
        // --- ANALOG AUX CHANNELS ---
        else if (event.axis == 4) {
            FlightConfigService.getInstance().getFlightConfig().setChannel5(val);
        } else if (event.axis == 5) {
            FlightConfigService.getInstance().getFlightConfig().setChannel6(val);
        } else if (event.axis == 6) {
            FlightConfigService.getInstance().getFlightConfig().setChannel7(val);
        } else if (event.axis == 7) {
            FlightConfigService.getInstance().getFlightConfig().setChannel8(val);
        }
    }
}