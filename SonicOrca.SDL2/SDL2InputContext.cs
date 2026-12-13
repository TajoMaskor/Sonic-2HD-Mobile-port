// Decompiled with JetBrains decompiler
// Type: SonicOrca.SDL2.SDL2InputContext
// Assembly: SonicOrca.SDL2, Version=2.0.1012.10520, Culture=neutral, PublicKeyToken=null
// MVID: 8E58CAA6-91C2-4B5A-9120-3E146868C58C
// Assembly location: C:\Games\S2HD_2.0.1012-rc2\SonicOrca.SDL2.dll

using SDL2;
using SonicOrca.Geometry;
using SonicOrca.Input;
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;

namespace SonicOrca.SDL2
{

    public class SDL2InputContext : InputContext, IDisposable
    {
      private readonly SDL2Platform _platform;
      private readonly IntPtr _windowHandle;
      private readonly List<IntPtr> _gameControllers = new List<IntPtr>();
      private readonly List<IntPtr> _haptic = new List<IntPtr>();
      private SDL.SDL_Event[] events = new SDL.SDL_Event[512 /*0x0200*/];

      // --- Touch controls (Android) -------------------------------------------------
      // Normalized finger positions (0..1, origin top-left as reported by
      // Android MotionEvent through SDLActivity). Anchor = position where the
      // finger went down; current = latest position.
      private sealed class TouchPoint
      {
        public float AnchorX;
        public float AnchorY;
        public float X;
        public float Y;
      }
      private readonly Dictionary<long, TouchPoint> _touches = new Dictionary<long, TouchPoint>();
      // Virtual button zones matching the on-screen overlay drawn by MainActivity:
      //   A (jump, South) centre (0.86, 0.72), B (East) (0.70, 0.86),
      //   C (West) (0.70, 0.58), Start (0.50, 0.07). D-pad is anchor-relative
      // in the bottom-left quadrant.
      private static bool InZone(float x, float y, float cx, float cy, float r) => Math.Abs(x - cx) <= r && Math.Abs(y - cy) <= r;

      public SDL2InputContext(SDL2Platform platform)
      {
        this._platform = platform;
        this._windowHandle = ((SDL2WindowContext) this._platform.Window).WindowHandle;
        Trace.WriteLine("Initialising SDL2 joystick");
        if (SDL.SDL_InitSubSystem(512U /*0x0200*/) != 0)
          throw SDL2Exception.FromError("Unable to initialise SDL2 joystick subsystem.");
        Trace.WriteLine("Initialising SDL2 game controller");
        if (SDL.SDL_InitSubSystem(8192U /*0x2000*/) != 0)
          throw SDL2Exception.FromError("Unable to initialise SDL2 game controller subsystem.");
        Trace.WriteLine("Initialising SDL2 haptic");
        if (SDL.SDL_InitSubSystem(4096U /*0x1000*/) != 0)
          throw SDL2Exception.FromError("Unable to initialise SDL2 haptic subsystem.");
        this.FindGameControllers();
        SDL.SDL_StopTextInput();
      }

      public void Dispose()
      {
        SDL.SDL_StopTextInput();
        Trace.WriteLine("Quitting SDL2 haptic");
        SDL.SDL_QuitSubSystem(4096U /*0x1000*/);
        Trace.WriteLine("Quitting SDL2 game controller");
        SDL.SDL_QuitSubSystem(8192U /*0x2000*/);
        Trace.WriteLine("Quitting SDL2 joystick");
        SDL.SDL_QuitSubSystem(512U /*0x0200*/);
      }

      private void FindGameControllers()
      {
        this._gameControllers.Clear();
        for (int joystick_index = 0; joystick_index < SDL.SDL_NumJoysticks(); ++joystick_index)
        {
          if (SDL.SDL_IsGameController(joystick_index) != SDL.SDL_bool.SDL_FALSE)
          {
            IntPtr gamecontroller = SDL.SDL_GameControllerOpen(joystick_index);
            if (gamecontroller != IntPtr.Zero)
            {
              IntPtr zero = IntPtr.Zero;
              IntPtr joystick = SDL.SDL_GameControllerGetJoystick(gamecontroller);
              this._gameControllers.Add(gamecontroller);
              IntPtr haptic = SDL.SDL_HapticOpenFromJoystick(joystick);
              if (haptic != IntPtr.Zero && SDL.SDL_HapticRumbleInit(haptic) != 0)
                haptic = IntPtr.Zero;
              this._haptic.Add(haptic);
            }
          }
        }
      }

      private void VibrateController(int index, double left, double right, int duration)
      {
        if (this._haptic.Count <= index)
          return;
        IntPtr haptic = this._haptic[index];
        if (haptic == IntPtr.Zero)
          return;
        SDL.SDL_HapticRumblePlay(haptic, (float) ((left + right) / 2.0), (uint) duration);
      }

      public override unsafe void UpdateCurrentState()
      {
        int num1 = 0;
        this.TextInput = (string) null;
        int num2 = SDL.SDL_PeepEvents(this.events, this.events.Length, SDL.SDL_eventaction.SDL_PEEKEVENT, SDL.SDL_EventType.SDL_FIRSTEVENT, SDL.SDL_EventType.SDL_LASTEVENT);
        SDL.SDL_Event _event;
        for (int index1 = 0; index1 < num2; ++index1)
        {
          _event = this.events[index1];
          switch (_event.type)
          {
            case SDL.SDL_EventType.SDL_TEXTINPUT:
              IntPtr text = (IntPtr) (void*) _event.text.text;
              byte[] bytes = new byte[32 /*0x20*/];
              int index2 = 0;
              while (index2 < 32 /*0x20*/ && (bytes[index2] = Marshal.ReadByte(text, index2)) != (byte) 0)
                ++index2;
              this.TextInput = Encoding.UTF8.GetString(bytes, 0, index2);
              break;
            case SDL.SDL_EventType.SDL_MOUSEWHEEL:
              num1 = _event.wheel.y;
              break;
            case SDL.SDL_EventType.SDL_FINGERDOWN:
            case SDL.SDL_EventType.SDL_FINGERMOTION:
              {
                long fid = _event.tfinger.fingerId;
                TouchPoint tp;
                if (!_touches.TryGetValue(fid, out tp))
                {
                  tp = new TouchPoint();
                  this._touches[fid] = tp;
                }
                if (_event.type == SDL.SDL_EventType.SDL_FINGERDOWN)
                {
                  tp.AnchorX = _event.tfinger.x;
                  tp.AnchorY = _event.tfinger.y;
                }
                tp.X = _event.tfinger.x;
                tp.Y = _event.tfinger.y;
                break;
              }
            case SDL.SDL_EventType.SDL_FINGERUP:
              this._touches.Remove(_event.tfinger.fingerId);
              break;
          }
        }
        do
        {
        }
        while (SDL.SDL_PollEvent(out _event) != 0);
        int numkeys;
        IntPtr keyboardState1 = SDL.SDL_GetKeyboardState(out numkeys);
        bool[] keys = new bool[numkeys];
        for (int ofs = 0; ofs < numkeys; ++ofs)
          keys[ofs] = Marshal.ReadByte(keyboardState1, ofs) > (byte) 0;
        // --- Virtual touch controls -> keyboard + gamepad (player 1) ---
        // Scancodes used by SonicOrca.Controller: arrows 80/79/82/81 (L/R/U/D),
        // A=4 (Action1), S=22 (Action2/jump), D=7 (Action3), Enter=40 (Start).
        bool touchLeft = false, touchRight = false, touchUp = false, touchDown = false;
        bool touchA = false, touchB = false, touchC = false, touchStart = false;
        if (OperatingSystem.IsAndroid())
        {
          foreach (TouchPoint tp in this._touches.Values)
          {
            if (SDL2InputContext.InZone(tp.X, tp.Y, 0.86f, 0.72f, 0.10f))
              touchA = true;
            else if (SDL2InputContext.InZone(tp.X, tp.Y, 0.70f, 0.86f, 0.10f))
              touchB = true;
            else if (SDL2InputContext.InZone(tp.X, tp.Y, 0.70f, 0.58f, 0.10f))
              touchC = true;
            else if (SDL2InputContext.InZone(tp.X, tp.Y, 0.50f, 0.07f, 0.06f))
              touchStart = true;
            else if (tp.AnchorX < 0.35f && tp.AnchorY > 0.45f)
            {
              float dx = tp.X - tp.AnchorX;
              float dy = tp.Y - tp.AnchorY;
              const float dead = 0.035f;
              if (dx < -dead) touchLeft = true;
              else if (dx > dead) touchRight = true;
              if (dy < -dead) touchUp = true;
              else if (dy > dead) touchDown = true;
            }
          }
          void SetKey(int scancode, bool down)
          {
            if (down && scancode >= 0 && scancode < keys.Length)
              keys[scancode] = true;
          }
          SetKey(80, touchLeft);
          SetKey(79, touchRight);
          SetKey(82, touchUp);
          SetKey(81, touchDown);
          SetKey(22, touchA);
          SetKey(7, touchB);
          SetKey(4, touchC);
          SetKey(40, touchStart);
        }
        int x1;
        int y;
        uint mouseState1 = SDL.SDL_GetMouseState(out x1, out y);
        SDL.SDL_GetWindowSize(this._windowHandle, out int _, out int _);
        MouseState mouseState2 = new MouseState();
        mouseState2.X = x1;
        mouseState2.Y = y;
        mouseState2.Left = (mouseState1 & SDL.SDL_BUTTON_LMASK) > 0U;
        mouseState2.Middle = (mouseState1 & SDL.SDL_BUTTON_MMASK) > 0U;
        mouseState2.Right = (mouseState1 & SDL.SDL_BUTTON_RMASK) > 0U;
        mouseState2.Wheel = (double) num1;
        KeyboardState keyboardState2 = new KeyboardState(keys);
        GamePadInputState[] array = Enumerable.Range(0, 4).Select<int, GamePadInputState>((Func<int, GamePadInputState>) (x => new GamePadInputState())).ToArray<GamePadInputState>();
        for (int index = 0; index < this._gameControllers.Count; ++index)
        {
          IntPtr gameController = this._gameControllers[index];
          SDL.SDL_GameControllerGetJoystick(gameController);
          GamePadInputState gamePadInputState = array[index];
          double minTolerance = 0.2;
          double maxTolerance = 0.75;
          gamePadInputState.South = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_A);
          gamePadInputState.East = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_B);
          gamePadInputState.West = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_X);
          gamePadInputState.North = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_Y);
          gamePadInputState.Start = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_START);
          gamePadInputState.Select = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_BACK);
          gamePadInputState.LeftBumper = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_LEFTSHOULDER);
          gamePadInputState.RightBumper = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_RIGHTSHOULDER);
          gamePadInputState.LeftAxisButton = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_LEFTSTICK);
          gamePadInputState.RightAxisButton = this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_RIGHTSTICK);
          Vector2i vector2i = new Vector2i();
          if (this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_DPAD_LEFT))
            vector2i.X = -1;
          if (this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_DPAD_RIGHT))
            vector2i.X = 1;
          if (this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_DPAD_UP))
            vector2i.Y = -1;
          if (this.IsGameControllerButtonDown(gameController, SDL.SDL_GameControllerButton.SDL_CONTROLLER_BUTTON_DPAD_DOWN))
            vector2i.Y = 1;
          gamePadInputState.POV = vector2i;
          gamePadInputState.LeftAxis = this.GetGameControllerAxis(gameController, SDL.SDL_GameControllerAxis.SDL_CONTROLLER_AXIS_LEFTX, SDL.SDL_GameControllerAxis.SDL_CONTROLLER_AXIS_LEFTY, minTolerance, maxTolerance);
          gamePadInputState.RightAxis = this.GetGameControllerAxis(gameController, SDL.SDL_GameControllerAxis.SDL_CONTROLLER_AXIS_RIGHTX, SDL.SDL_GameControllerAxis.SDL_CONTROLLER_AXIS_RIGHTY, minTolerance, maxTolerance);
          gamePadInputState.LeftTrigger = this.GetGameControllerAxis(gameController, SDL.SDL_GameControllerAxis.SDL_CONTROLLER_AXIS_TRIGGERLEFT, minTolerance, maxTolerance);
          gamePadInputState.RightTrigger = this.GetGameControllerAxis(gameController, SDL.SDL_GameControllerAxis.SDL_CONTROLLER_AXIS_TRIGGERRIGHT, minTolerance, maxTolerance);
          array[index] = gamePadInputState;
        }
        if (OperatingSystem.IsAndroid())
        {
          GamePadInputState pad0 = array[0];
          Vector2i pov = pad0.POV;
          // touchLeft/Right/Up/Down/A/B/C/Start were computed above and already
          // folded into the keyboard state; mirror them onto the gamepad so
          // gamepad-only call sites (menus, logo skip via Start) also work.
          // Recompute from the keyboard snapshot for simplicity/robustness:
          System.Collections.Generic.IReadOnlyList<bool> kk = keyboardState2.Keys;
          if (kk.Count > 82)
          {
            if (kk[80]) pov.X = -1;
            if (kk[79]) pov.X = 1;
            if (kk[82]) pov.Y = -1;
            if (kk[81]) pov.Y = 1;
          }
          pad0.POV = pov;
          if (kk.Count > 40 && kk[40]) pad0.Start = true;
          if (kk.Count > 22 && kk[22]) pad0.South = true;
          if (kk.Count > 7 && kk[7]) pad0.East = true;
          if (kk.Count > 4 && kk[4]) pad0.West = true;
          array[0] = pad0;
        }
        this.CurrentState = new InputState(mouseState2, keyboardState2, array);
        GamePadOutputState[] gamePad = this.OutputState.GamePad;
        if (!this.IsVibrationEnabled || this.OutputState.GamePad == null)
          return;
        for (int index = 0; index < gamePad.Length; ++index)
          this.VibrateController(index, gamePad[index].LeftVibration, gamePad[index].RightVibration, 4000);
      }

      private bool IsGameControllerButtonDown(IntPtr controller, SDL.SDL_GameControllerButton button)
      {
        return SDL.SDL_GameControllerGetButton(controller, button) > (byte) 0;
      }

      private Vector2 GetGameControllerAxis(
        IntPtr controller,
        SDL.SDL_GameControllerAxis x,
        SDL.SDL_GameControllerAxis y,
        double minTolerance,
        double maxTolerance)
      {
        return new Vector2(this.GetGameControllerAxis(controller, x, minTolerance, maxTolerance), this.GetGameControllerAxis(controller, y, minTolerance, maxTolerance));
      }

      private double GetGameControllerAxis(
        IntPtr controller,
        SDL.SDL_GameControllerAxis axis,
        double minTolerance,
        double maxTolerance)
      {
        double num1 = (double) SDL.SDL_GameControllerGetAxis(controller, axis) / (double) short.MaxValue;
        double num2 = Math.Abs(num1);
        if (num2 < minTolerance)
          return 0.0;
        return num2 > maxTolerance ? 1.0 * (double) Math.Sign(num1) : (num2 - minTolerance) / (maxTolerance - minTolerance) * (double) Math.Sign(num1);
      }

      public override char GetKeyCode(int scancode)
      {
        return (char) SDL.SDL_GetKeyFromScancode((SDL.SDL_Scancode) scancode);
      }
    }
}
