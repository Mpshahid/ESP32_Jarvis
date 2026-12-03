// Sofia PC Link: locks this PC when Sofia (the wall tablet) sees you have left the room, and wakes its screen when you
// come back, so Windows Hello can sign you in. It never knows your password.
//
// Every 2 s it asks Sofia over the home Wi-Fi whether you are in the room. Each request and each answer is signed with
// the link code from Sofia's Settings > Camera & presence > Your PC (HMAC-SHA256 over the time and a random nonce), so
// nothing else on the network can learn who is home or make this PC lock. It locks only once the PC itself has also had
// no keyboard or mouse use for 2 minutes (if Sofia can't see your desk, using the PC keeps it unlocked).
//
// Build: build.ps1 (uses the C# compiler that comes with Windows). It runs in the tray; build.ps1 -Install also starts it
// at every sign-in. Config and log: %APPDATA%\SofiaPcLink (the code is encrypted for your Windows account).

using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Win32;

namespace SofiaPcLink
{
    static class Program
    {
        [STAThread]
        static void Main()
        {
            bool first;
            using (var one = new Mutex(true, "Local\\SofiaPcLink", out first))
            {
                if (!first) return;                                   // already running
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Application.Run(new Tray());
            }
        }
    }

    /// <summary>Where Sofia is and the link code (encrypted for this Windows account), in %APPDATA%\SofiaPcLink\config.txt.</summary>
    class Config
    {
        public static readonly string Dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "SofiaPcLink");
        static readonly string FilePath = Path.Combine(Dir, "config.txt");
        public string Tab = "";                                       // her address on the Wi-Fi (found by itself)
        public string Code = "";                                      // the link code (plain only in memory)
        public bool Paused;

        public static Config Load()
        {
            var c = new Config();
            try
            {
                foreach (var line in File.ReadAllLines(FilePath))
                {
                    int i = line.IndexOf('=');
                    if (i <= 0) continue;
                    string k = line.Substring(0, i).Trim(), v = line.Substring(i + 1).Trim();
                    if (k == "tab") c.Tab = v;
                    else if (k == "paused") c.Paused = v == "true";
                    else if (k == "code") c.Code = Unprotect(v);
                }
            }
            catch (Exception) { }
            return c;
        }

        public void Save()
        {
            Directory.CreateDirectory(Dir);
            File.WriteAllLines(FilePath, new[] { "tab=" + Tab, "paused=" + (Paused ? "true" : "false"), "code=" + Protect(Code) });
        }

        /// <summary>The code as Sofia keeps it: letters and digits only, upper case.</summary>
        public static string Normal(string code) { return Regex.Replace((code ?? "").ToUpperInvariant(), "[^A-Z0-9]", ""); }

        static string Protect(string s)
        {
            if (s.Length == 0) return "";
            return Convert.ToBase64String(ProtectedData.Protect(Encoding.UTF8.GetBytes(s), null, DataProtectionScope.CurrentUser));
        }

        static string Unprotect(string s)
        {
            try { return Encoding.UTF8.GetString(ProtectedData.Unprotect(Convert.FromBase64String(s), null, DataProtectionScope.CurrentUser)); }
            catch (Exception) { return ""; }
        }
    }

    /// <summary>%APPDATA%\SofiaPcLink\log.txt (the link code is never written to it).</summary>
    static class Log
    {
        static readonly object Gate = new object();
        public static string FilePath { get { return Path.Combine(Config.Dir, "log.txt"); } }

        public static void Write(string text)
        {
            lock (Gate)
            {
                try
                {
                    Directory.CreateDirectory(Config.Dir);
                    var f = new FileInfo(FilePath);
                    if (f.Exists && f.Length > 256 * 1024) { File.Delete(FilePath + ".old"); File.Move(FilePath, FilePath + ".old"); }
                    File.AppendAllText(FilePath, DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + "  " + text + Environment.NewLine);
                }
                catch (Exception) { }
            }
        }
    }

    /// <summary>
    /// What Sofia said (signed): you are in the room, asleep (after "good night"), since when; and a lock or wake she asks
    /// for (a routine step, or you asking her), with its id so it is done once.
    /// </summary>
    class Answer
    {
        public bool Present, Asleep;
        public long Since, Cid;
        public string Cmd = "";
    }

    static class Sofia
    {
        public const int Port = 47321;
        static readonly RandomNumberGenerator Rng = RandomNumberGenerator.Create();

        /// <summary>Asks the Sofia at host; null if she doesn't answer, or the answer isn't signed with this code.</summary>
        public static Answer Ask(string host, string code, int timeoutMs)
        {
            byte[] key = Encoding.UTF8.GetBytes(code);
            var nb = new byte[16];
            lock (Rng) Rng.GetBytes(nb);
            string n = Hex(nb);
            string t = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds().ToString();
            string a = Hex(Hmac(key, "pc|" + t + "|" + n));
            string body;
            try
            {
                var req = (HttpWebRequest)WebRequest.Create("http://" + host + ":" + Port + "/sofia/pc?t=" + t + "&n=" + n + "&a=" + a);
                req.Timeout = timeoutMs; req.ReadWriteTimeout = timeoutMs; req.Proxy = null; req.KeepAlive = false;
                using (var resp = (HttpWebResponse)req.GetResponse())
                using (var r = new StreamReader(resp.GetResponseStream(), Encoding.UTF8)) body = r.ReadToEnd();
            }
            catch (Exception) { return null; }
            var present = Regex.Match(body, "\"present\":(true|false)");
            var asleep = Regex.Match(body, "\"asleep\":(true|false)");
            var since = Regex.Match(body, "\"since\":(\\d+)");
            var cmd = Regex.Match(body, "\"cmd\":\"(lock|wake|)\"");
            var cid = Regex.Match(body, "\"cid\":(\\d+)");
            var sig = Regex.Match(body, "\"sig\":\"([0-9a-f]{64})\"");
            if (!present.Success || !asleep.Success || !since.Success || !cmd.Success || !cid.Success || !sig.Success) return null;
            string want = Hex(Hmac(key, "sofia|" + n + "|" + present.Groups[1].Value + "|" + asleep.Groups[1].Value + "|" +
                since.Groups[1].Value + "|" + cmd.Groups[1].Value + "|" + cid.Groups[1].Value));
            if (!Same(want, sig.Groups[1].Value)) return null;            // not her, or not this code
            return new Answer { Present = present.Groups[1].Value == "true", Asleep = asleep.Groups[1].Value == "true",
                Since = long.Parse(since.Groups[1].Value), Cmd = cmd.Groups[1].Value, Cid = long.Parse(cid.Groups[1].Value) };
        }

        /// <summary>
        /// Finds Sofia on this PC's home network: every address on its /24 that has her port open, then the one that answers
        /// signed with this code. Virtual adapters (VirtualBox, Hyper-V, VPNs) are skipped. Takes a couple of seconds.
        /// </summary>
        public static string Find(string code)
        {
            var hosts = new List<string>();
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                string d = (ni.Description + " " + ni.Name).ToLowerInvariant();
                if (d.Contains("virtual") || d.Contains("vethernet") || d.Contains("vpn") || d.Contains("hyper-v")) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    var b = ua.Address.GetAddressBytes();
                    bool home = (b[0] == 192 && b[1] == 168) || b[0] == 10 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31);
                    if (!home) continue;
                    for (int i = 1; i < 255; i++) if (i != b[3]) hosts.Add(b[0] + "." + b[1] + "." + b[2] + "." + i);
                }
            }
            var clients = new List<TcpClient>();
            var probes = new List<KeyValuePair<string, Task>>();
            foreach (var h in hosts.Distinct())
            {
                var c = new TcpClient();
                clients.Add(c);
                try { probes.Add(new KeyValuePair<string, Task>(h, c.ConnectAsync(h, Port))); } catch (Exception) { }
            }
            try { Task.WaitAll(probes.Select(p => p.Value).ToArray(), 1500); } catch (Exception) { }
            var open = probes.Where(p => p.Value.Status == TaskStatus.RanToCompletion).Select(p => p.Key).ToList();
            foreach (var c in clients) { try { c.Close(); } catch (Exception) { } }
            foreach (var h in open) if (Ask(h, code, 2500) != null) return h;
            return null;
        }

        static byte[] Hmac(byte[] key, string text) { using (var h = new HMACSHA256(key)) return h.ComputeHash(Encoding.UTF8.GetBytes(text)); }

        static string Hex(byte[] b)
        {
            var s = new StringBuilder(b.Length * 2);
            foreach (var x in b) s.Append(x.ToString("x2"));
            return s.ToString();
        }

        static bool Same(string a, string b)
        {
            if (a.Length != b.Length) return false;
            int d = 0;
            for (int i = 0; i < a.Length; i++) d |= a[i] ^ b[i];
            return d == 0;
        }
    }

    static class Native
    {
        [DllImport("user32.dll")] public static extern bool LockWorkStation();
        [DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint flags);
        [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);
        [DllImport("user32.dll", SetLastError = true)] public static extern uint SendInput(uint count, INPUT[] inputs, int size);
        [DllImport("user32.dll")] static extern bool GetLastInputInfo(ref LASTINPUTINFO info);
        [DllImport("user32.dll", SetLastError = true)] public static extern IntPtr RegisterPowerSettingNotification(IntPtr recipient, ref Guid setting, int flags);

        const uint ES_SYSTEM_REQUIRED = 0x1, ES_DISPLAY_REQUIRED = 0x2;
        const uint WM_SYSCOMMAND = 0x0112;
        static readonly IntPtr SC_MONITORPOWER = (IntPtr)0xF170;

        [StructLayout(LayoutKind.Sequential)] struct LASTINPUTINFO { public uint cbSize; public uint dwTime; }
        [StructLayout(LayoutKind.Sequential)] public struct MOUSEINPUT { public int dx, dy; public uint mouseData, dwFlags, time; public IntPtr dwExtraInfo; }
        [StructLayout(LayoutKind.Sequential)] public struct INPUT { public uint type; public MOUSEINPUT mi; }

        /// <summary>Seconds since the last keyboard or mouse use on this PC.</summary>
        public static double IdleSeconds()
        {
            var i = new LASTINPUTINFO();
            i.cbSize = (uint)Marshal.SizeOf(i);
            if (!GetLastInputInfo(ref i)) return 0;
            return unchecked((uint)Environment.TickCount - i.dwTime) / 1000.0;
        }

        /// <summary>
        /// Turns the screen on: resets the display timer, asks the monitor to power on (through our own window), and nudges
        /// the mouse by nothing (input is what wakes a lock screen; Windows may refuse it while locked). Says what worked.
        /// </summary>
        public static string WakeScreen(IntPtr window)
        {
            uint st = SetThreadExecutionState(ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED);
            bool pm = PostMessage(window, WM_SYSCOMMAND, SC_MONITORPOWER, (IntPtr)(-1));
            var inputs = new INPUT[2];
            inputs[0].type = 0; inputs[0].mi.dx = 1; inputs[0].mi.dwFlags = 0x0001;       // MOUSEEVENTF_MOVE, relative
            inputs[1].type = 0; inputs[1].mi.dx = -1; inputs[1].mi.dwFlags = 0x0001;
            uint sent = SendInput(2, inputs, Marshal.SizeOf(typeof(INPUT)));
            int err = sent == 0 ? Marshal.GetLastWin32Error() : 0;
            return "display timer " + (st != 0 ? "reset" : "refused") + ", monitor " + (pm ? "asked" : "refused") +
                ", mouse " + (sent == 2 ? "nudged" : "refused (" + err + ")");
        }
    }

    /// <summary>Hears the screen go on and off (for the log, and to know whether a wake is needed and worked).</summary>
    class DisplayWatcher : NativeWindow
    {
        static readonly Guid ConsoleDisplayState = new Guid("6FE69556-704A-47A0-8F24-C28D936FDA47");
        public volatile int State = 1;                                // 0 off, 1 on, 2 dimmed

        [StructLayout(LayoutKind.Sequential, Pack = 4)]
        struct POWERBROADCAST_SETTING { public Guid PowerSetting; public uint DataLength; public int Data; }

        public DisplayWatcher()
        {
            CreateHandle(new CreateParams());
            var g = ConsoleDisplayState;
            Native.RegisterPowerSettingNotification(Handle, ref g, 0);
        }

        protected override void WndProc(ref Message m)
        {
            if (m.Msg == 0x218 && m.WParam.ToInt64() == 0x8013)           // WM_POWERBROADCAST, PBT_POWERSETTINGCHANGE
            {
                var ps = (POWERBROADCAST_SETTING)Marshal.PtrToStructure(m.LParam, typeof(POWERBROADCAST_SETTING));
                if (ps.PowerSetting == ConsoleDisplayState)
                {
                    State = ps.Data;
                    Log.Write("screen " + (State == 0 ? "off" : State == 1 ? "on" : "dimmed"));
                }
            }
            base.WndProc(ref m);
        }
    }

    /// <summary>The tray icon, and the asking: lock when Sofia says you have left, wake the screen when you are back.</summary>
    class Tray : ApplicationContext
    {
        readonly NotifyIcon icon = new NotifyIcon();
        readonly ToolStripMenuItem status = new ToolStripMenuItem("Starting...");
        readonly ToolStripMenuItem pause = new ToolStripMenuItem("Pause");
        readonly Icon iconHere, iconAway, iconOff;
        readonly DisplayWatcher display = new DisplayWatcher();
        readonly Control ui = new Control();
        readonly System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer();
        readonly Config cfg = Config.Load();
        /// <summary>Seconds without keyboard or mouse use before it locks after Sofia says you've left.</summary>
        const int IdleToLock = 120;
        volatile bool locked;
        bool busy, linking, findNow = true, lockPending;
        int misses;
        long lastCid;                                                 // the last lock or wake done (each is done once)
        Answer last;                                                  // the last thing she said

        public Tray()
        {
            ui.CreateControl();
            iconHere = Dot(Color.FromArgb(61, 255, 184));
            iconAway = Dot(Color.FromArgb(255, 176, 32));
            iconOff = Dot(Color.FromArgb(96, 110, 122));
            status.Enabled = false;
            pause.CheckOnClick = true;
            pause.Checked = cfg.Paused;
            pause.Click += delegate { cfg.Paused = pause.Checked; cfg.Save(); lockPending = false; Log.Write(cfg.Paused ? "paused" : "resumed"); Show(); };
            var menu = new ContextMenuStrip();
            menu.Items.Add(status);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add(pause);
            menu.Items.Add("Link with Sofia...", null, delegate { LinkDialog(); });
            menu.Items.Add("Open the log", null, delegate { try { System.Diagnostics.Process.Start("notepad.exe", "\"" + Log.FilePath + "\""); } catch (Exception) { } });
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Exit", null, delegate { Quit(); });
            icon.ContextMenuStrip = menu;
            icon.Icon = iconOff;
            icon.Text = "Sofia PC Link";
            icon.Visible = true;
            icon.DoubleClick += delegate { LinkDialog(); };
            SystemEvents.SessionSwitch += OnSessionSwitch;
            // started while the PC is locked (its lock screen is LogonUI): the switch events only say what changes from now
            locked = System.Diagnostics.Process.GetProcessesByName("LogonUI").Length > 0;
            Log.Write("started" + (locked ? " (the PC is locked)" : ""));
            timer.Interval = 2000;
            timer.Tick += delegate { Poll(); };
            timer.Start();
            if (cfg.Code.Length == 0) ui.BeginInvoke((MethodInvoker)delegate { LinkDialog(); });
            Show();
        }

        void Quit()
        {
            timer.Stop();
            SystemEvents.SessionSwitch -= OnSessionSwitch;
            icon.Visible = false;
            Log.Write("stopped");
            ExitThread();
        }

        void OnSessionSwitch(object sender, SessionSwitchEventArgs e)
        {
            if (e.Reason == SessionSwitchReason.SessionLock) { locked = true; Log.Write("PC locked"); }
            else if (e.Reason == SessionSwitchReason.SessionUnlock) { locked = false; lockPending = false; Log.Write("PC unlocked"); }
        }

        /// <summary>Asks Sofia (off the UI thread); finds her again when she has moved or stopped answering.</summary>
        void Poll()
        {
            if (busy || cfg.Code.Length == 0) return;
            busy = true;
            string code = cfg.Code, tab = cfg.Tab;
            bool find = findNow || tab.Length == 0 || misses == 5 || (misses > 5 && misses % 30 == 0);
            findNow = false;
            ThreadPool.QueueUserWorkItem(delegate
            {
                Answer a = null;
                string at = tab;
                try
                {
                    if (at.Length > 0) a = Sofia.Ask(at, code, 2500);
                    if (a == null && find)
                    {
                        string found = Sofia.Find(code);
                        if (found != null) { at = found; a = Sofia.Ask(at, code, 2500); }
                    }
                }
                catch (Exception e) { Log.Write("asking failed: " + e.Message); }
                ui.BeginInvoke((MethodInvoker)delegate { busy = false; Heard(a, at); });
            });
        }

        void Heard(Answer a, string at)
        {
            if (a == null)
            {
                if (++misses == 3) Log.Write("Sofia isn't answering (is the PC link on in her Settings, and is she on the Wi-Fi?)");
                Show();
                return;
            }
            if (at != cfg.Tab) { cfg.Tab = at; cfg.Save(); Log.Write("Sofia found at " + at); }
            if (misses >= 3) Log.Write("Sofia is answering again");
            misses = 0;
            var was = last;
            last = a;
            // a lock or wake she asks for (a routine step, or you asked her): done once, whatever the room says
            if (a.Cid != 0 && a.Cid != lastCid)
            {
                lastCid = a.Cid;
                if (cfg.Paused) Log.Write("Sofia asks to " + a.Cmd + " the PC (paused: nothing done)");
                else if (a.Cmd == "lock") { Log.Write("Sofia asks to lock the PC"); if (!locked) Native.LockWorkStation(); lockPending = false; }
                else if (a.Cmd == "wake") Log.Write("Sofia asks to wake the PC (" + Native.WakeScreen(display.Handle) + ")");
            }
            if (was == null) { Log.Write("Sofia says you're " + Where(a)); Show(); return; }   // nothing to do on the first answer
            bool away = !a.Present || a.Asleep, wasAway = !was.Present || was.Asleep;
            if (away && !wasAway)
            {
                Log.Write("Sofia says you've " + (a.Asleep ? "gone to sleep" : "left the room"));
                lockPending = !cfg.Paused && !locked;
            }
            if (!away) lockPending = false;
            if (a.Present && !was.Present)
            {
                if (cfg.Paused) Log.Write("Sofia sees you're back (paused: nothing done)");
                else if (locked || display.State != 1) Log.Write("Sofia sees you're back: waking the screen (" + Native.WakeScreen(display.Handle) + ")");
                else Log.Write("Sofia sees you're back (the PC is already on)");
            }
            // lock once the PC has been idle 2 minutes too: if Sofia can't see your desk, using or reading on the PC keeps it
            // open (when you really leave, it has been idle that long by the time she says so)
            if (lockPending && !cfg.Paused)
            {
                if (locked) lockPending = false;
                else if (Native.IdleSeconds() >= IdleToLock)
                {
                    lockPending = false;
                    Log.Write("locking the PC (idle " + (int)Native.IdleSeconds() + " s)");
                    Native.LockWorkStation();
                }
            }
            Show();
        }

        static string Where(Answer a) { return a.Asleep ? "asleep" : a.Present ? "in the room" : "away"; }

        /// <summary>The icon, its tooltip (63 characters at most) and the status line say how things stand.</summary>
        void Show()
        {
            string line;
            Icon ic;
            if (cfg.Code.Length == 0) { line = "Not linked: right-click > Link with Sofia"; ic = iconOff; }
            else if (misses >= 3 || last == null) { line = misses >= 3 ? "Can't reach Sofia" : "Looking for Sofia..."; ic = iconOff; }
            else if (cfg.Paused) { line = "Paused"; ic = iconOff; }
            else if (last.Asleep) { line = "Sofia: you're asleep" + (lockPending ? " (locks when idle)" : ""); ic = iconAway; }
            else if (!last.Present) { line = "Sofia: you've left" + (lockPending ? " (locks when idle)" : ""); ic = iconAway; }
            else { line = "Sofia: you're in the room"; ic = iconHere; }
            status.Text = line;
            string tip = "Sofia PC Link - " + line;
            icon.Text = tip.Length > 63 ? tip.Substring(0, 63) : tip;
            icon.Icon = ic;
        }

        void LinkDialog()
        {
            if (linking) return;
            linking = true;
            try
            {
                using (var f = new Form())
                {
                    f.Text = "Link with Sofia";
                    f.FormBorderStyle = FormBorderStyle.FixedDialog;
                    f.MaximizeBox = false; f.MinimizeBox = false; f.ShowInTaskbar = true; f.TopMost = true;
                    f.StartPosition = FormStartPosition.CenterScreen;
                    f.AutoSize = true; f.AutoSizeMode = AutoSizeMode.GrowAndShrink;
                    f.AutoScaleDimensions = new SizeF(96F, 96F);      // sizes below are at 100 %: scaled to the screen
                    f.AutoScaleMode = AutoScaleMode.Dpi;
                    f.Padding = new Padding(14);
                    f.Font = new Font("Segoe UI", 10f);
                    var p = new TableLayoutPanel { ColumnCount = 1, AutoSize = true, Dock = DockStyle.Fill };
                    p.Controls.Add(new Label { Text = "On Sofia: Settings > Camera & presence > Your PC > SHOW.\nType the link code:", AutoSize = true });
                    var code = new TextBox { Width = 320, CharacterCasing = CharacterCasing.Upper, Font = new Font("Consolas", 13f) };
                    p.Controls.Add(code);
                    p.Controls.Add(new Label { Text = "\nSofia's address (leave it: she is found by herself):", AutoSize = true });
                    var addr = new TextBox { Width = 320, Text = cfg.Tab };
                    p.Controls.Add(addr);
                    var ok = new Button { Text = "Link", DialogResult = DialogResult.OK, AutoSize = true };
                    var cancel = new Button { Text = "Cancel", DialogResult = DialogResult.Cancel, AutoSize = true };
                    var row = new FlowLayoutPanel { AutoSize = true, FlowDirection = FlowDirection.RightToLeft, Dock = DockStyle.Fill };
                    row.Controls.Add(cancel); row.Controls.Add(ok);
                    p.Controls.Add(row);
                    f.Controls.Add(p);
                    f.AcceptButton = ok; f.CancelButton = cancel;
                    if (f.ShowDialog() != DialogResult.OK) return;
                    string c = Config.Normal(code.Text);
                    if (c.Length != 16) { MessageBox.Show("The link code has 16 letters and digits, like ABCD-EFGH-JKLM-NPQR.", "Sofia PC Link"); return; }
                    cfg.Code = c; cfg.Tab = addr.Text.Trim(); cfg.Save();
                    last = null; misses = 0; findNow = true; lockPending = false;
                    Log.Write("linked with a new code");
                    icon.ShowBalloonTip(3000, "Sofia PC Link", "Looking for Sofia...", ToolTipIcon.Info);
                    Show();
                }
            }
            finally { linking = false; }
        }

        static Icon Dot(Color c)
        {
            var bmp = new Bitmap(32, 32);
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                g.Clear(Color.Transparent);
                using (var ring = new Pen(Color.FromArgb(0, 216, 255), 3f)) g.DrawEllipse(ring, 2, 2, 27, 27);
                using (var b = new SolidBrush(c)) g.FillEllipse(b, 8, 8, 16, 16);
            }
            return Icon.FromHandle(bmp.GetHicon());
        }
    }
}
