using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace LanDrop
{
    // One invitation owns exactly the file handles chosen at creation. URLs are opaque
    // indexes; no part of an HTTP request is ever interpreted as a filesystem path.
    internal sealed class TransferServer : IDisposable
    {
        private const int MaxClients = 12;
        private const int MaxHeader = 16384;
        private const int HeaderTimeout = 10000;
        private static readonly CultureInfo Invariant = CultureInfo.InvariantCulture;
        private readonly object gate = new object();
        private readonly HashSet<TcpClient> clients = new HashSet<TcpClient>();
        private readonly IPAddress address;
        private readonly uint subnet, mask;
        private readonly FileStream[] files;
        private readonly long[] lengths;
        private readonly string[] fileHeaders, tags;
        private readonly string basePath;
        private readonly byte[] page;
        private TcpListener listener;
        private string authority;
        private volatile bool disposed;
        private int active, completed;
        private long sent;

        internal int ActiveDownloads { get { return disposed ? 0 : Volatile.Read(ref active); } }
        internal int CompletedDownloads { get { return Volatile.Read(ref completed); } }
        internal long SentBytes { get { return Interlocked.Read(ref sent); } }

        internal TransferServer(IPAddress address, IPAddress mask, string[] paths,
            Func<string[], long[], string, string> renderPage)
        {
            if (address == null || address.AddressFamily != AddressFamily.InterNetwork ||
                address.Equals(IPAddress.Any) || address.GetAddressBytes()[0] >= 224)
                throw new ArgumentException("请选择本机的 IPv4 地址。", "address");
            if (mask == null || mask.AddressFamily != AddressFamily.InterNetwork)
                throw new ArgumentException("需要 IPv4 子网掩码。", "mask");
            this.address = address;
            this.mask = IPv4(mask);
            uint hostBits = ~this.mask;
            if (this.mask == 0 || (hostBits & (hostBits + 1U)) != 0)
                throw new ArgumentException("子网掩码无效。", "mask");
            subnet = IPv4(address) & this.mask;
            if (paths == null || paths.Length == 0) throw new ArgumentException("请先选择文件。", "paths");
            if (renderPage == null) throw new ArgumentNullException("renderPage");

            byte[] secret = new byte[24];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(secret);
            basePath = "/" + Convert.ToBase64String(secret).Replace('+', '-').Replace('/', '_') + "/";
            files = new FileStream[paths.Length];
            lengths = new long[paths.Length];
            fileHeaders = new string[paths.Length];
            tags = new string[paths.Length];
            var names = new string[paths.Length];
            try
            {
                for (int i = 0; i < files.Length; ++i)
                {
                    string path = Path.GetFullPath(paths[i]);
                    names[i] = Path.GetFileName(path);
                    if (!File.Exists(path)) throw new FileNotFoundException("无法打开所选文件。", names[i]);
                    files[i] = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
                    lengths[i] = files[i].Length;
                    tags[i] = "\"" + Guid.NewGuid().ToString("N") + "\"";
                    fileHeaders[i] = Attachment(names[i], i) + "ETag: " + tags[i] + "\r\nAccept-Ranges: bytes\r\n";
                }
                page = Encoding.UTF8.GetBytes(renderPage(names, (long[])lengths.Clone(), basePath));
            }
            catch
            {
                Dispose();
                throw;
            }
        }

        private static uint IPv4(IPAddress ip)
        {
            var b = ip.GetAddressBytes();
            return ((uint)b[0] << 24) | ((uint)b[1] << 16) | ((uint)b[2] << 8) | b[3];
        }

        internal string Start()
        {
            lock (gate)
            {
                if (disposed) throw new ObjectDisposedException("TransferServer");
                if (listener == null)
                {
                    var server = new TcpListener(address, 0);
                    try
                    {
                        server.ExclusiveAddressUse = true;
                        server.Start(MaxClients);
                        authority = ((IPEndPoint)server.LocalEndpoint).ToString();
                        listener = server;
                        var thread = new Thread(new ThreadStart(delegate { Accept(server); }));
                        thread.IsBackground = true;
                        thread.Start();
                    }
                    catch
                    {
                        listener = null;
                        server.Stop();
                        throw;
                    }
                }
                return "http://" + authority + basePath;
            }
        }

        private void Accept(TcpListener server)
        {
            while (!disposed)
            {
                TcpClient client = null;
                try
                {
                    client = server.AcceptTcpClient();
                    IPAddress remote = ((IPEndPoint)client.Client.RemoteEndPoint).Address;
                    if (remote.AddressFamily != AddressFamily.InterNetwork || (IPv4(remote) & mask) != subnet)
                        continue;
                    lock (gate)
                    {
                        if (disposed || clients.Count >= MaxClients) continue;
                        clients.Add(client);
                        if (ThreadPool.QueueUserWorkItem(Handle, client)) client = null; // worker owns socket
                        else clients.Remove(client);
                    }
                }
                catch (SocketException) { if (!disposed) Thread.Sleep(100); }
                catch (ObjectDisposedException) { return; }
                catch (InvalidOperationException) { return; }
                finally { if (client != null) client.Close(); }
            }
        }

        private void Handle(object state)
        {
            var client = (TcpClient)state;
            try
            {
                if (disposed) return;
                client.SendTimeout = 30000;
                using (NetworkStream stream = client.GetStream())
                {
                    string header = ReadHeader(stream);
                    if (header == null) { Error(stream, "400 Bad Request"); return; }
                    Serve(stream, header);
                }
            }
            catch (IOException) { } // browser cancelled, timed out, or server stopped
            catch (SocketException) { }
            catch (InvalidOperationException) { }
            finally
            {
                client.Close();
                lock (gate) clients.Remove(client);
            }
        }

        // Absolute deadline as well as a size cap, so dribbled bytes cannot keep a slot forever.
        private static string ReadHeader(NetworkStream stream)
        {
            var buffer = new byte[MaxHeader];
            var elapsed = Stopwatch.StartNew();
            int length = 0;
            while (length < buffer.Length)
            {
                long remaining = HeaderTimeout - elapsed.ElapsedMilliseconds;
                if (remaining <= 0) return null;
                stream.ReadTimeout = (int)remaining;
                int count = stream.Read(buffer, length, buffer.Length - length);
                if (count == 0) return null;
                int start = Math.Max(0, length - 3);
                length += count;
                for (int i = start; i + 3 < length; ++i)
                    if (buffer[i] == 13 && buffer[i + 1] == 10 && buffer[i + 2] == 13 && buffer[i + 3] == 10)
                        return Encoding.ASCII.GetString(buffer, 0, i);
            }
            return null;
        }

        private void Serve(NetworkStream stream, string header)
        {
            string[] lines = header.Split(new[] { "\r\n" }, StringSplitOptions.None);
            string[] request = lines[0].Split(' ');
            if (request.Length != 3 || (request[2] != "HTTP/1.1" && request[2] != "HTTP/1.0"))
            { Error(stream, "400 Bad Request"); return; }
            bool head = request[0] == "HEAD";
            if (!head && request[0] != "GET")
            { Error(stream, "405 Method Not Allowed", "Allow: GET, HEAD\r\n"); return; }

            var fields = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            for (int i = 1; i < lines.Length; ++i)
            {
                string line = lines[i];
                int colon = line.IndexOf(':');
                if (colon <= 0 || line.IndexOfAny(new[] { '\0', '\r', '\n' }) >= 0)
                { Error(stream, "400 Bad Request"); return; }
                string key = line.Substring(0, colon);
                if (key.Trim() != key || fields.ContainsKey(key))
                { Error(stream, "400 Bad Request"); return; }
                fields.Add(key, line.Substring(colon + 1).Trim());
            }
            string value;
            if (!fields.TryGetValue("Host", out value) || value != authority)
            { Error(stream, "403 Forbidden"); return; }
            if (fields.ContainsKey("Transfer-Encoding") || fields.ContainsKey("Expect") ||
                (fields.TryGetValue("Content-Length", out value) && value != "0"))
            { Error(stream, "400 Bad Request"); return; }

            string target = request[1];
            if (target == basePath)
            {
                WriteHeader(stream, "200 OK", page.LongLength, "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Security-Policy: base-uri 'none'; frame-ancestors 'none'; form-action 'none'\r\n");
                if (!head) stream.Write(page, 0, page.Length);
                return;
            }
            int index;
            if (!target.StartsWith(basePath, StringComparison.Ordinal) ||
                !int.TryParse(target.Substring(basePath.Length), NumberStyles.None, Invariant, out index) ||
                index < 0 || index >= files.Length || target != basePath + index.ToString(Invariant))
            { Error(stream, "404 Not Found"); return; }

            long length = lengths[index], first = 0, last = length - 1;
            string range;
            bool partial = fields.TryGetValue("Range", out range) &&
                (!fields.TryGetValue("If-Range", out value) || value == tags[index]);
            string extra = fileHeaders[index];
            if (partial)
            {
                if (!ParseRange(range, length, out first, out last))
                {
                    Error(stream, "416 Range Not Satisfiable",
                        "Accept-Ranges: bytes\r\nContent-Range: bytes */" + length.ToString(Invariant) + "\r\n");
                    return;
                }
                extra += string.Format(Invariant, "Content-Range: bytes {0}-{1}/{2}\r\n", first, last, length);
            }
            WriteHeader(stream, partial ? "206 Partial Content" : "200 OK", last - first + 1, extra);
            if (head) return;

            Interlocked.Increment(ref active);
            try
            {
                var file = files[index];
                var buffer = new byte[128 * 1024];
                long offset = first;
                while (offset <= last && !disposed)
                {
                    int count;
                    // Keep each seek/read pair atomic. Never hold this lock during a network write.
                    lock (file)
                    {
                        if (disposed) return;
                        if (file.Position != offset) file.Position = offset;
                        count = file.Read(buffer, 0, (int)Math.Min(buffer.Length, last - offset + 1));
                    }
                    if (count <= 0 || disposed) return;
                    stream.Write(buffer, 0, count);
                    offset += count;
                    Interlocked.Add(ref sent, count);
                }
                // A resumed transfer counts once its final segment reaches EOF, not on HEAD/probes.
                if (!disposed && offset == length) Interlocked.Increment(ref completed);
            }
            finally { Interlocked.Decrement(ref active); }
        }

        private static bool ParseRange(string range, long size, out long first, out long last)
        {
            first = 0;
            last = size - 1;
            if (size == 0 || !range.StartsWith("bytes=", StringComparison.OrdinalIgnoreCase)) return false;
            string[] pair = range.Substring(6).Split('-');
            if (pair.Length != 2) return false;
            long count;
            if (pair[0].Length == 0)
            {
                if (!long.TryParse(pair[1], NumberStyles.None, Invariant, out count) || count <= 0) return false;
                first = size - Math.Min(count, size);
            }
            else
            {
                if (!long.TryParse(pair[0], NumberStyles.None, Invariant, out first) || first >= size) return false;
                if (pair[1].Length != 0)
                {
                    if (!long.TryParse(pair[1], NumberStyles.None, Invariant, out count) || count < first) return false;
                    last = Math.Min(last, count);
                }
            }
            return true;
        }

        private static void Error(NetworkStream stream, string status, string extra = "")
        {
            WriteHeader(stream, status, 0, extra);
        }

        private static void WriteHeader(NetworkStream stream, string status, long length, string extra)
        {
            byte[] header = Encoding.ASCII.GetBytes("HTTP/1.1 " + status + "\r\nConnection: close\r\n" +
                "Cache-Control: private, no-store\r\nReferrer-Policy: no-referrer\r\n" +
                "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n" +
                "Content-Length: " + length.ToString(Invariant) + "\r\n" + extra + "\r\n");
            stream.Write(header, 0, header.Length);
        }

        private static string Attachment(string name, int index)
        {
            string mime;
            switch (Path.GetExtension(name).ToLowerInvariant())
            {
                case ".apk": mime = "application/vnd.android.package-archive"; break;
                case ".zip": mime = "application/zip"; break;
                case ".pdf": mime = "application/pdf"; break;
                case ".jpg": case ".jpeg": mime = "image/jpeg"; break;
                case ".png": mime = "image/png"; break;
                case ".mp4": mime = "video/mp4"; break;
                case ".mp3": mime = "audio/mpeg"; break;
                default: mime = "application/octet-stream"; break;
            }
            const string safe = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-~";
            var encoded = new StringBuilder();
            foreach (byte b in Encoding.UTF8.GetBytes(name))
            {
                if (safe.IndexOf((char)b) >= 0) encoded.Append((char)b);
                else encoded.Append('%').Append(b.ToString("X2", Invariant));
            }
            var fallback = new StringBuilder();
            foreach (char ch in name) fallback.Append(safe.IndexOf(ch) >= 0 ? ch : '_');
            if (fallback.Length == 0 || fallback[0] == '_' || fallback[0] == '.')
                fallback.Insert(0, "file-" + index.ToString(Invariant));
            return "Content-Type: " + mime + "\r\nContent-Security-Policy: sandbox; default-src 'none'\r\n" +
                "Content-Disposition: attachment; filename=\"" + fallback + "\"; filename*=UTF-8''" + encoded + "\r\n";
        }

        public void Dispose()
        {
            lock (gate)
            {
                if (disposed) return;
                disposed = true;
                if (listener != null) listener.Stop();
                foreach (var client in clients)
                {
                    try { client.Close(); }
                    catch (SocketException) { }
                }
                clients.Clear();
            }
            foreach (var file in files)
                if (file != null) lock (file) file.Dispose();
        }
    }
}
