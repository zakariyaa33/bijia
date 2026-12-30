using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace LanDrop
{
    internal static class Checks
    {
        static void Check(bool condition, string message) { if(!condition) throw new Exception(message); }
        static void Snapshot(MainWindow ui, string key)
        {
            var panel = ui.Ui<Border>("Surface");
            panel.Measure(new Size(920,612));
            panel.Arrange(new Rect(0,0,920,612));
            panel.UpdateLayout();
            panel.Dispatcher.Invoke(DispatcherPriority.Render, new Action(()=>{}));
            var rt = new RenderTargetBitmap(920,612,96,96,PixelFormats.Pbgra32);
            rt.Render(panel);
            var png = new PngBitmapEncoder();
            png.Frames.Add(BitmapFrame.Create(rt));
            using(var file=File.Create(Path.Combine(".local", "LanDrop-"+key+".png"))) png.Save(file);
        }
        static void Click(MainWindow ui, string name)
        {
            var control = ui.Ui<Button>(name);
            Check(control.IsEnabled, name+" disabled");
            control.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        }
        [STAThread]
        public static int Main(string[] args)
        {
            try
            {
                var app = new Application();
                var ui = new MainWindow();
                Console.WriteLine("Window created, network " + (ui.selected == null ? "none" : ui.selected.Title));
                Check(!ui.Ui<Button>("Share").IsEnabled, "No files");
                Snapshot(ui,"empty");
                var folder = Directory.CreateDirectory(Path.Combine(".local","LanDrop-qa-"+Guid.NewGuid().ToString("N"))).FullName;
                var sample = Path.Combine(folder,"夏天 & 假日 旅行照片.jpg");
                File.WriteAllText(sample,"test 123");
                var zip = Path.Combine(folder,"项目资料.zip");
                File.WriteAllText(zip,"some more data");
                var apk = Directory.GetFiles("dist","Shijia-*.apk")
                    .Where(path => File.Exists(path+".sha256"))
                    .OrderByDescending(path => File.GetLastWriteTimeUtc(path)).FirstOrDefault();
                Check(apk!=null,"Build a signed APK and its SHA-256 file before running this check.");
                ui.AddPaths(new[]{apk,sample,zip,apk});
                Check(ui.Ui<TextBlock>("Count").Text == "3","Duplicate file");
                Snapshot(ui,"selected");
                ui.selected = new Network {Address=IPAddress.Loopback, Mask=IPAddress.Parse("255.255.255.255"), Name="Loopback"};
                Click(ui,"Share");
                Check(ui.server!=null && ui.url.StartsWith("http://127.0.0.1:"),"Listener");
                string first = ui.url;
                Snapshot(ui,"sharing");
                using(var wc=new WebClient())
                {
                    wc.Proxy=null;
                    wc.Encoding=System.Text.Encoding.UTF8;
                    string html=wc.DownloadString(first);
                    string expectedSize=(new FileInfo(apk).Length/1000000000m).ToString("0.##",System.Globalization.CultureInfo.InvariantCulture)+" GB";
                    Check(html.Contains(Path.GetFileName(apk)) && html.Contains(expectedSize) && html.Contains("&amp;") && !html.Contains(folder),"Page");
                    Check(wc.DownloadString(first+"1")=="test 123" && wc.DownloadString(first+"2")=="some more data","Multi-file");
                    Console.WriteLine("PASS page and multi-file download");
                }
                if(args.Length>0 && args[0]=="--full")
                {
                    var req=(HttpWebRequest)WebRequest.Create(first+"0"); req.Proxy=null;
                    using(var response=req.GetResponse())
                    using(var stream=response.GetResponseStream())
                    using(var sha=SHA256.Create())
                    {
                        Check(response.ContentLength==new FileInfo(apk).Length,"File size");
                        string digest=BitConverter.ToString(sha.ComputeHash(stream)).Replace("-","").ToLowerInvariant();
                        Check(digest==File.ReadAllText(apk+".sha256").Split(' ')[0],"APK mismatch");
                        Console.WriteLine("PASS whole APK "+response.ContentLength+" bytes "+digest);
                    }
                }
                ui.UpdateStatus();
                Click(ui,"Share");
                Check(ui.server==null && ui.Ui<Image>("Code").Source==null, "Stop handler");
                using (var socket=new TcpClient())
                {
                    try {socket.Connect(IPAddress.Loopback,new Uri(first).Port); throw new Exception("Listener still running");}
                    catch(SocketException){}
                }
                Click(ui,"Clear");
                Check(ui.Ui<TextBlock>("Count").Text=="0","Clear");
                ui.AddPaths(new[]{apk});
                Click(ui,"Share");
                Check(ui.url != first && ui.server!=null,"Fresh URL");
                using(var wc=new WebClient())
                {
                    wc.Proxy=null;
                    wc.Encoding=System.Text.Encoding.UTF8;
                    Check(wc.DownloadString(ui.url).Contains("下载文件"),"Single page");
                }
                ui.until=DateTime.UtcNow.AddSeconds(-1);
                ui.UpdateStatus();
                Check(ui.server==null,"Timeout");
                Click(ui,"Share");
                ui.Window.Close();
                Check(ui.server==null,"Close");
                File.Delete(sample);
                File.Delete(zip);
                Directory.Delete(folder,false);
                app.Shutdown();
                Console.WriteLine("PASS stop, clear, single file, new URL, expiration and close");
                return 0;
            }
            catch(Exception ex) {Console.Error.WriteLine(ex.ToString());return 1;}
        }
    }
}
