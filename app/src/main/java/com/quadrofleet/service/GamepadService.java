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

    // shared with the sender and the rescue logic
    private static volatile boolean connectedNow;
    private static volatile boolean everConnected;
    private static volatile long lastInputNs;            // last time a polled axis actually changed
    private static volatile boolean polledLive;          // attached and read at least once since connect
    private static volatile long lastPollNs;             // last successful read of the device
    private int openedInstanceId = -1;                   // SDL instance ID of the device we opened
    private final short[] lastPolled = new short[8];
    private boolean polledOnce;

    /**
     * A controller is plugged in, attached and has been read since it was (re)connected. Its positions are
     * read straight from the device (SDL keeps the value of each axis from the first report), so an
     * untouched controller is live: its switches and sticks are known.
     */
    public static boolean controllerLive() {
        // a read within the last 250 ms: a stalled poller must not leave an old "live" visible (audit H4)
        return connectedNow && polledLive && System.nanoTime() - lastPollNs < 250_000_000L;
    }

    public static boolean controllerConnected() {
        return connectedNow;
    }

    public static boolean everConnected() {
        return everConnected;
    }

    private void setConnected(boolean c) {
        isControllerConnected = c;
        connectedNow = c;
        if (c) everConnected = true;
        lastInputNs = 0;
        polledOnce = false;
        polledLive = false;
    }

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
                        if (sdlJoyStick == null && !isVirtualJoystick(evt.jdevice.which)) {
                            sdlGameController = SDL_GameControllerOpen(evt.jdevice.which);
                            if (sdlGameController != null) {
                                System.out.println("Gamepad connected: " + SDL_GameControllerName(sdlGameController));
                                openedInstanceId = SDL_JoystickInstanceID(io.github.libsdl4j.api.gamecontroller.SdlGamecontroller
                                        .SDL_GameControllerGetJoystick(sdlGameController)).intValue();
                                setConnected(true);
                            }
                        }
                        break;

                    case SDL_CONTROLLERDEVICEREMOVED:
                        // only our device: unplugging some other joystick must not look like losing the Pocket (H4)
                        if (sdlGameController != null && evt.jdevice.which == openedInstanceId) {
                            System.out.println("Gamepad disconnected");
                            sdlGameController = null;
                            setConnected(false);
                        }
                        break;

                    case SDL_JOYDEVICEADDED:
                        // Fallback to Joystick API if GameController API fails or for raw access
                        if (sdlJoyStick == null && !isVirtualJoystick(evt.jdevice.which)) {
                            sdlJoyStick = SDL_JoystickOpen(evt.jdevice.which);
                            if (sdlJoyStick != null) {
                                System.out.println("Joystick connected: " + SDL_JoystickName(sdlJoyStick));
                                openedInstanceId = SDL_JoystickInstanceID(sdlJoyStick).intValue();
                                setConnected(true);
                            }
                        }
                        break;

                    case SDL_JOYDEVICEREMOVED:
                        if (sdlJoyStick != null && evt.jdevice.which == openedInstanceId) {
                            System.out.println("Joystick disconnected");
                            sdlJoyStick = null;
                            setConnected(false);
                        }
                        break;

                    case SDL_JOYAXISMOTION:
                        // Not used: axes are polled below. On unplug SDL queues fake "back to the start
                        // position" axis events (review section 4 / L1); polling an attached device can't see those.
                        break;
                }
            }

            pollAxes(sdlJoyStick != null ? sdlJoyStick
                    : sdlGameController != null ? io.github.libsdl4j.api.gamecontroller.SdlGamecontroller
                    .SDL_GameControllerGetJoystick(sdlGameController) : null);

            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                running = false;
                break;
            }
        }
        SDL_Quit();
    }
    
    /**
     * vJoy (used by the laggy-sticks practice tool) stays in Windows' joystick list once installed. The station
     * takes the first joystick it sees, so without this it could fly on vJoy instead of the radio.
     */
    static boolean isVirtualJoystick(int deviceIndex) {
        String name = io.github.libsdl4j.api.joystick.SdlJoystick.SDL_JoystickNameForIndex(deviceIndex);
        boolean virtual = name != null && name.toLowerCase(java.util.Locale.ROOT).contains("vjoy");
        if (virtual) System.out.println("Ignoring virtual joystick: " + name);
        return virtual;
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

    /** Reads every axis straight from the attached device; marks input when a value really changes. */
    private void pollAxes(SDL_Joystick j) {
        if (j == null || !isControllerConnected || !SDL_JoystickGetAttached(j)) return;
        int n = Math.min(8, SDL_JoystickNumAxes(j));
        if (n < 5) {                                     // no ARM channel (axis 4): not a usable controller
            polledLive = false;
            return;
        }
        for (int axis = 0; axis < n; axis++) {
            short v = SDL_JoystickGetAxis(j, axis);
            if (!polledOnce || v != lastPolled[axis]) {
                if (polledOnce && Math.abs(v - lastPolled[axis]) > 200) lastInputNs = System.nanoTime();
                lastPolled[axis] = v;
                updateAxis(axis, v);
            }
        }
        polledOnce = true;
        polledLive = true;
        lastPollNs = System.nanoTime();
    }

    private void updateAxis(int axis, short value) {
        // Convert -32768..32767 to -1.0..1.0
        double val = GamepadHelper.convertShortToDouble(value);
        updateAxisValue(axis, val);
    }

    private void updateAxisValue(int axis, double val) {
        if (axis == 0) {
            FlightConfigService.getInstance().getFlightConfig().setRoll(val);
        } else if (axis == 1) {
            FlightConfigService.getInstance().getFlightConfig().setPitch(-val); // Inverted
        } else if (axis == 3) {
            FlightConfigService.getInstance().getFlightConfig().setYaw(val);
        } else if (axis == 2) {
            FlightConfigService.getInstance().getFlightConfig().setThrottle(val);
        } 
        // --- ANALOG AUX CHANNELS ---
        else if (axis == 4) {
            FlightConfigService.getInstance().getFlightConfig().setChannel5(val);
        } else if (axis == 5) {
            FlightConfigService.getInstance().getFlightConfig().setChannel6(val);
        } else if (axis == 6) {
            FlightConfigService.getInstance().getFlightConfig().setChannel7(val);
        } else if (axis == 7) {
            FlightConfigService.getInstance().getFlightConfig().setChannel8(val);
        }
    }
}