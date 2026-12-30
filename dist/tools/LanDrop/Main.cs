using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Reflection;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Microsoft.Win32;

namespace LanDrop
{
    internal sealed class Network
    {
        internal IPAddress Address, Mask;
        internal string Name;
        internal int Rank;
        internal string Title { get { return Name + "  ·  " + Address; } }

        internal static List<Network> Find()
        {
            var result = new List<Network>();
            foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (adapter.OperationalStatus != OperationalStatus.Up ||
                    adapter.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                    adapter.NetworkInterfaceType == NetworkInterfaceType.Tunnel) continue;
                try
                {
                    var properties = adapter.GetIPProperties();
                    int score = properties.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any)) ? 4 : 0;
                    if (adapter.NetworkInterfaceType == NetworkInterfaceType.Wireless80211) score += 2;
                    if (adapter.NetworkInterfaceType == NetworkInterfaceType.Ethernet) score++;
                    foreach (var row in properties.UnicastAddresses)
                    {
                        var addr = row.Address;
                        if (addr.AddressFamily != AddressFamily.InterNetwork) continue;
                        byte[] b = addr.GetAddressBytes();
                        if (!(b[0] == 10 || b[0] == 192 && b[1] == 168 || b[0] == 172 && b[1] >= 16 && b[1] <= 31)) continue;
                        var mask = row.IPv4Mask;
                        if (mask == null || mask.Equals(IPAddress.Any) || mask.Equals(IPAddress.Broadcast)) continue;
                        result.Add(new Network { Address=addr, Mask=mask, Name=adapter.Name, Rank=score });
                    }
                }
                catch (NetworkInformationException) { }
            }
            return result.OrderByDescending(a => a.Rank).ToList();
        }
    }

    internal class MainWindow
    {
        internal readonly Window Window;
        readonly List<FileInfo> files = new List<FileInfo>();
        readonly DispatcherTimer clock = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(500) };
        readonly string hint;
        internal Network selected;
        internal TransferServer server;
        internal string url;
        internal DateTime until;
        DateTime copyUntil;
        bool sharing { get { return server != null; } }
        internal T Ui<T>(string name) where T : FrameworkElement { return (T)Window.FindName(name); }
        Button Btn(string name) { return Ui<Button>(name); }
        TextBlock Txt(string name) { return Ui<TextBlock>(name); }
        void Show(string name, bool visible) { Ui<FrameworkElement>(name).Visibility = visible ? Visibility.Visible : Visibility.Collapsed; }
        static Brush ColorOf(string color) { return (Brush)new BrushConverter().ConvertFromString(color); }
        internal MainWindow()
        {
            using (var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("Main.xaml"))
                Window = (Window)XamlReader.Load(stream);
            var work = SystemParameters.WorkArea;
            double scale = Math.Min(1, Math.Min((work.Width-8)/920, (work.Height-8)/612));
            Window.Width = 920*scale;
            Window.Height = 612*scale;
            hint = Txt("Note").Text;
            RefreshNetwork();
            Btn("NetworkButton").Click += delegate { OpenMenu(); };
            Btn("Mini").Click += delegate { Window.WindowState = WindowState.Minimized; };
            Btn("Exit").Click += delegate { Window.Close(); };
            Window.Closed += delegate { Stop(false); };
            Ui<Border>("Bar").MouseLeftButtonDown += delegate(object sender, MouseButtonEventArgs e) {
                if (e.ButtonState == MouseButtonState.Pressed) Window.DragMove();
            };
            Btn("Help").Click += delegate {
                Info("1. 电脑可插网线，手机请连接同一路由器的 Wi-Fi。避免使用访客网络。\n\n" +
                     "2. 多网卡时，点击右上角选择与手机同网段的地址。网络变化后，请停止并重新分享。\n\n" +
                     "3. 若 Windows 询问防火墙权限，请仅在可信的专用网络中允许此应用。手机请用系统浏览器打开链接。\n\n" +
                     "4. 文件通过局域网 HTTP 传输，未加密。获得链接的同网段设备可以下载选中的文件。30 分钟后自动停止，正在进行的下载也会断开。");
            };
            Btn("Choose").Click += delegate { Choose(); };
            Btn("Add").Click += delegate { Choose(); };
            Btn("Clear").Click += delegate { if (!sharing) { files.Clear(); Refresh(); } };
            Btn("Share").Click += delegate { if (sharing) Stop(false); else Begin(); };
            Btn("Copy").Click += delegate {
                if (!sharing) return;
                try { Clipboard.SetText(url); copyUntil = DateTime.UtcNow.AddSeconds(2); Btn("Copy").Content = "已复制"; }
                catch (Exception) { Info("暂时无法访问剪贴板，请稍后重试。"); }
            };
            Window.PreviewDragOver += delegate(object sender, DragEventArgs e) {
                e.Effects = !sharing && e.Data.GetDataPresent(DataFormats.FileDrop) ? DragDropEffects.Copy : DragDropEffects.None;
                e.Handled = true;
            };
            Window.Drop += delegate(object sender, DragEventArgs e) {
                var items = e.Data.GetData(DataFormats.FileDrop) as string[];
                if (!sharing && items != null) AddPaths(items);
                e.Handled = true;
            };
            clock.Tick += delegate { UpdateStatus(); };
            Refresh();
        }
        void Info(string message) { MessageBox.Show(Window,message,"轻传",MessageBoxButton.OK,MessageBoxImage.Information); }

        void RefreshNetwork()
        {
            try
            {
                var nets = Network.Find();
                var prev = selected;
                selected = nets.FirstOrDefault(n => prev != null && n.Address.Equals(prev.Address)) ?? nets.FirstOrDefault();
            }
            catch (Exception) { selected = null; }
            Txt("NetworkName").Text = selected == null ? "未连接局域网 · 点击刷新" : selected.Title;
        }

        void OpenMenu()
        {
            if (sharing) return;
            RefreshNetwork();
            var menu = new ContextMenu { PlacementTarget = Btn("NetworkButton"), Placement = PlacementMode.Bottom, FontSize=14, Padding=new Thickness(5) };
            try
            {
                foreach (var entry in Network.Find())
                {
                    var item = new MenuItem { Header = entry.Title, IsChecked = selected != null && entry.Address.Equals(selected.Address), Padding=new Thickness(9,6,9,6) };
                    item.Click += delegate { selected = entry; Txt("NetworkName").Text = entry.Title; };
                    menu.Items.Add(item);
                }
            }
            catch (NetworkInformationException) { }
            if (menu.Items.Count > 0) menu.Items.Add(new Separator());
            var reload = new MenuItem { Header="刷新网络列表", Padding=new Thickness(9,6,9,6) };
            reload.Click += delegate { RefreshNetwork(); };
            menu.Items.Add(reload);
            menu.IsOpen = true;
        }

        void Choose()
        {
            if (sharing) return;
            var dialog = new OpenFileDialog { Title="选择要发给手机的文件", Filter="所有文件 (*.*)|*.*", Multiselect=true, CheckFileExists=true };
            try { if (dialog.ShowDialog(Window) == true) AddPaths(dialog.FileNames); }
            catch (Exception ex) { Info("无法选择文件。\n" + ex.Message); }
        }

        internal void AddPaths(IEnumerable<string> paths)
        {
            if (sharing) return;
            int skipped = 0;
            var existing = new HashSet<string>(files.Select(f => f.FullName), StringComparer.OrdinalIgnoreCase);
            foreach (var path in paths)
            {
                try
                {
                    var f = new FileInfo(path);
                    if (!f.Exists) { skipped++; continue; }
                    if (existing.Add(f.FullName)) files.Add(f);
                }
                catch (Exception) { skipped++; }
            }
            Refresh();
            if (skipped > 0) Txt("Note").Text = "已跳过 " + skipped + " 项。文件夹请先压缩为 ZIP 文件。";
            Ui<ScrollViewer>("ListArea").ScrollToEnd();
        }

        static string FormatSize(double bytes)
        {
            string[] units = { "B", "KB", "MB", "GB", "TB", "PB" };
            int unit = 0;
            while (bytes >= 1000 && unit < units.Length-1) { bytes /= 1000; ++unit; }
            return bytes.ToString("0.##") + " " + units[unit];
        }

        UIElement Row(FileInfo file)
        {
            string ext = file.Extension.TrimStart('.').ToUpperInvariant();
            if (ext.Length == 0 || ext.Length > 5) ext = "FILE";
            string tone = "#245CDF", fill = "#EAF1FF";
            switch (ext)
            {
                case "APK": case "XLSX": case "XLS": tone="#078167";fill="#E1F6EF";break;
                case "PDF": case "PPT": case "PPTX": tone="#C6463E";fill="#FFEEE9";break;
                case "7Z": case "ZIP": case "RAR": tone="#A76505";fill="#FFF3D8";break;
                case "JPG": case "JPEG": case "PNG": case "HEIC": tone="#8252C8";fill="#F3ECFF";break;
            }
            var content = new DockPanel { LastChildFill=true, Margin = new Thickness(0,10,6,10) };
            var icon = new Border { Width=47, Height=47, CornerRadius=new CornerRadius(11), Background=ColorOf(fill),
                Child=new TextBlock {Text=ext, Foreground=ColorOf(tone), FontSize=ext.Length>4 ? 11:13, FontFamily=new FontFamily("Segoe UI"), FontWeight=FontWeights.Bold,
                HorizontalAlignment=HorizontalAlignment.Center,VerticalAlignment=VerticalAlignment.Center} };
            content.Children.Add(icon);
            if (!sharing)
            {
                var remove = new Button { ToolTip="移除 " + file.Name, Width=32, Height=32, Padding=new Thickness(0), Foreground=ColorOf("#7889A2"),
                    Content="×", FontFamily=new FontFamily("Segoe UI"), FontSize=21 };
                System.Windows.Automation.AutomationProperties.SetName(remove,"移除 " + file.Name);
                remove.Click += delegate { if (!sharing) { files.Remove(file); Refresh(); } };
                DockPanel.SetDock(remove,Dock.Right);
                content.Children.Add(remove);
            }
            var label = new StackPanel { Margin=new Thickness(13,0,10,0), VerticalAlignment=VerticalAlignment.Center };
            label.Children.Add(new TextBlock { Text=file.Name, ToolTip=file.FullName, TextTrimming=TextTrimming.CharacterEllipsis, FontWeight=FontWeights.Medium, FontSize=15 });
            label.Children.Add(new TextBlock { Text=FormatSize(file.Length), Margin=new Thickness(0,4,0,0), FontSize=13, Foreground=ColorOf("#657A99") });
            content.Children.Add(label);
            return new Border { BorderThickness=new Thickness(0,0,0,1), BorderBrush=ColorOf("#ECF0F6"), Child=content };
        }

        internal void Refresh()
        {
            bool any = files.Count > 0;
            var list = Ui<StackPanel>("Files");
            list.Children.Clear();
            foreach (var f in files) list.Children.Add(Row(f));
            Txt("Count").Text = files.Count.ToString();
            Txt("Total").Text = any ? "共 " + files.Count + " 个文件   ·   " + FormatSize(files.Sum(f=>(double)f.Length)) : "尚未选择文件";
            Txt("Note").Text = sharing ? "仅分享列表中的文件。关闭窗口或 30 分钟后停止分享。" : hint;
            Show("DropZone", !any);
            Show("ListArea",any);
            Show("Clear",any&&!sharing);
            Show("Add",any&&!sharing);
            Btn("Share").IsEnabled=any;
            Btn("Share").Content=sharing ? "停止分享" : "开始分享";
            Btn("Share").Foreground = ColorOf(sharing ? "#BC3F39" : "#FFFFFF");
            Btn("Share").Background = ColorOf(sharing ? "#FFF0ED" : "#245CDF");
            Btn("NetworkButton").IsEnabled=!sharing;
            Txt("State").Text = sharing ? "分享中" : "未分享";
            Txt("State").Foreground = ColorOf(sharing ? "#087B54" : "#5D708B");
            Ui<System.Windows.Shapes.Ellipse>("Dot").Fill = ColorOf(sharing ? "#0CA76B" : "#8F9FB4");
            Ui<Border>("Pill").Background = ColorOf(sharing ? "#DFF8EE" : "#F0F3F8");
            Show("Blank",!sharing);
            Show("Code",sharing);
            Show("Copy",sharing);
            Show("Detail",!sharing);
            Txt("Tip").Text=sharing ? "手机扫码，用浏览器打开" : any ? "点击下方按钮生成二维码" : "选择文件后即可生成二维码";
            Txt("Detail").Text="接收端无需安装软件";
            Btn("Copy").Content="复制下载链接";
        }

        static BitmapSource MakeQr(string link)
        {
            var pixels = Qr.Encode(link);
            int n = pixels.GetLength(0);
            const int scale = 8;
            int dim = (n+8)*scale;
            byte[] b = new byte[dim*dim];
            for (int y=0; y<dim; ++y)
                for (int x=0; x<dim; ++x)
                {
                    int j = y/scale-4, i = x/scale-4;
                    b[y*dim+x] = i>=0 && j>=0 && j<n && i<n && pixels[j,i] ? (byte)12 : (byte)255;
                }
            var bitmap = BitmapSource.Create(dim, dim, 96, 96, PixelFormats.Gray8, null, b, dim);
            bitmap.Freeze();
            return bitmap;
        }

        internal void Begin()
        {
            if (sharing || files.Count==0) return;
            if (selected==null) RefreshNetwork();
            if (selected==null) { Info("请先连接局域网，点击右上角刷新网络列表。"); return; }
            try
            {
                var paths = files.Select(f => f.FullName).ToArray();
                server = new TransferServer(selected.Address, selected.Mask, paths, PhonePage.Render);
                url = server.Start();
                Ui<Image>("Code").Source=MakeQr(url);
                files.Clear();
                files.AddRange(paths.Select(p=>new FileInfo(p)));
                until = DateTime.UtcNow.AddMinutes(30);
                copyUntil = DateTime.MinValue;
                Refresh();
                UpdateStatus();
                clock.Start();
            }
            catch(Exception ex)
            {
                Stop(false);
                Info("无法开始分享，请检查文件是否可读，以及右上角的网络连接。\n\n" + ex.Message);
            }
        }
        internal void UpdateStatus()
        {
            if (!sharing) return;
            var time = until - DateTime.UtcNow;
            if (time <= TimeSpan.Zero) { Stop(true); return; }
            if (copyUntil < DateTime.UtcNow) Btn("Copy").Content = "复制下载链接";
            int seconds = (int)Math.Ceiling(time.TotalSeconds);
            Txt("Tip").Text = String.Format("手机扫码接收   ·   剩余 {0:00}:{1:00}",seconds/60,seconds%60);
            int active = server.ActiveDownloads;
            long sent = server.SentBytes;
            string state = active>0 ? "正在发送" : sent>0 || server.CompletedDownloads>0 ? "等待下一次下载" : "等待手机下载";
            Txt("Total").Text = state + "   ·   已发送 " + FormatSize(sent);
        }
        internal void Stop(bool expired)
        {
            clock.Stop();
            if (server == null) return;
            server.Dispose();
            server = null;
            url = null;
            Ui<Image>("Code").Source=null;
            Refresh();
            Txt("Detail").Text = expired ? "分享已到期，原链接已失效" : "已停止分享，原链接已失效";
        }
    }

    internal static class Program
    {
        [STAThread]
        public static void Main()
        {
            try
            {
                var app = new Application();
                var ui = new MainWindow();
                app.Run(ui.Window);
            }
            catch (Exception ex)
            {
                MessageBox.Show(ex.GetBaseException().Message, "轻传", MessageBoxButton.OK, MessageBoxImage.Warning);
            }
        }
    }
}
