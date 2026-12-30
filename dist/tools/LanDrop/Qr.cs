using System;

namespace LanDrop
{
    // QR Code Model 2, version 5, error correction M, one ASCII byte-mode segment.
    // The renderer adds the four-module quiet zone on every side.
    internal static class Qr
    {
        private const int Size = 37;
        private const int DataPerBlock = 43;
        private const int ParityPerBlock = 24;

        internal static bool[,] Encode(string text)
        {
            if (text == null) throw new ArgumentNullException("text");
            if (text.Length > 84)
                throw new ArgumentException("The QR link must fit in 84 ASCII bytes.", "text");

            byte[] words = Codewords(text);
            bool[,] best = null;
            int bestScore = int.MaxValue;
            for (int mask = 0; mask < 8; mask++)
            {
                bool[,] candidate = Draw(words, mask);
                int score = Penalty(candidate);
                if (score < bestScore)
                {
                    best = candidate;
                    bestScore = score;
                }
            }
            return best;
        }

        private static byte[] Codewords(string text)
        {
            // 4 mode bits, 8 length bits, payload, then a 4-bit zero terminator.
            byte[] data = new byte[2 * DataPerBlock];
            data[0] = (byte)(0x40 | (text.Length >> 4));
            data[1] = (byte)((text.Length & 15) << 4);
            for (int i = 0; i < text.Length; i++)
            {
                int c = text[i];
                if (c > 127) throw new ArgumentException("The QR link must be ASCII.", "text");
                data[i + 1] |= (byte)(c >> 4);
                data[i + 2] = (byte)((c & 15) << 4);
            }
            for (int i = text.Length + 2; i < data.Length; i++)
                data[i] = (byte)(((i - text.Length) % 2 == 0) ? 0xEC : 0x11);

            // Reed-Solomon generator with consecutive roots 2^0 through 2^23.
            int[] generator = new int[ParityPerBlock + 1];
            generator[0] = 1;
            int root = 1;
            for (int i = 1; i <= ParityPerBlock; i++)
            {
                for (int j = i; j > 0; j--)
                    generator[j] ^= Multiply(generator[j - 1], root);
                root = Multiply(root, 2);
            }

            byte[] result = new byte[2 * (DataPerBlock + ParityPerBlock)];
            for (int block = 0; block < 2; block++)
            {
                byte[] work = new byte[DataPerBlock + ParityPerBlock];
                Array.Copy(data, block * DataPerBlock, work, 0, DataPerBlock);
                for (int i = 0; i < DataPerBlock; i++)
                {
                    int factor = work[i];
                    result[2 * i + block] = data[block * DataPerBlock + i];
                    for (int j = 1; j <= ParityPerBlock; j++)
                        work[i + j] ^= (byte)Multiply(factor, generator[j]);
                }
                for (int i = DataPerBlock; i < work.Length; i++)
                    result[2 * i + block] = work[i];
            }
            return result;
        }

        private static int Multiply(int a, int b)
        {
            int result = 0;
            while (b != 0)
            {
                if ((b & 1) != 0) result ^= a;
                b >>= 1;
                a <<= 1;
                if (a >= 256) a ^= 0x11D;
            }
            return result;
        }

        private static void Finder(bool?[,] fixedCells, int cx, int cy)
        {
            for (int y = Math.Max(0, cy - 4); y <= Math.Min(Size - 1, cy + 4); y++)
                for (int x = Math.Max(0, cx - 4); x <= Math.Min(Size - 1, cx + 4); x++)
                {
                    int distance = Math.Max(Math.Abs(x - cx), Math.Abs(y - cy));
                    fixedCells[y, x] = distance < 2 || distance == 3;
                }
        }

        private static bool[,] Draw(byte[] words, int mask)
        {
            // Null cells are available for data, ECC and the seven remainder bits.
            bool?[,] cells = new bool?[Size, Size];
            Finder(cells, 3, 3);
            Finder(cells, Size - 4, 3);
            Finder(cells, 3, Size - 4);
            for (int i = 8; i < Size - 8; i++)
                cells[6, i] = cells[i, 6] = (i & 1) == 0;
            for (int y = -2; y <= 2; y++)
                for (int x = -2; x <= 2; x++)
                    cells[30 + y, 30 + x] = Math.Max(Math.Abs(x), Math.Abs(y)) != 1;

            // BCH(15,5) format information. Level M contributes two zero bits.
            int remainder = mask << 10;
            for (int i = 14; i >= 10; i--)
                if ((remainder & (1 << i)) != 0) remainder ^= 0x537 << (i - 10);
            int format = ((mask << 10) | remainder) ^ 0x5412;
            for (int i = 0; i < 15; i++)
            {
                bool dark = (format & (1 << i)) != 0;
                if (i < 8) cells[i < 6 ? i : i + 1, 8] = dark;
                else cells[8, i == 8 ? 7 : 14 - i] = dark;
                if (i < 8) cells[8, Size - 1 - i] = dark;
                else cells[Size - 15 + i, 8] = dark;
            }
            cells[Size - 8, 8] = true;

            int bit = 0;
            bool upward = true;
            for (int right = Size - 1; right > 0; right -= 2)
            {
                if (right == 6) right--; // Skip the vertical timing pattern.
                for (int step = 0; step < Size; step++)
                {
                    int y = upward ? Size - 1 - step : step;
                    for (int x = right; x >= right - 1; x--)
                    {
                        if (cells[y, x].HasValue) continue;
                        bool raw = bit < words.Length * 8 &&
                            (words[bit / 8] & (0x80 >> (bit % 8))) != 0;
                        cells[y, x] = raw ^ Mask(mask, x, y);
                        bit++;
                    }
                }
                upward = !upward;
            }
            bool[,] result = new bool[Size, Size];
            for (int y = 0; y < Size; y++)
                for (int x = 0; x < Size; x++)
                    result[y, x] = cells[y, x].Value;
            return result;
        }

        private static bool Mask(int mask, int x, int y)
        {
            switch (mask)
            {
                case 0: return (x + y) % 2 == 0;
                case 1: return y % 2 == 0;
                case 2: return x % 3 == 0;
                case 3: return (x + y) % 3 == 0;
                case 4: return (y / 2 + x / 3) % 2 == 0;
                case 5: return x * y % 2 + x * y % 3 == 0;
                case 6: return (x * y % 2 + x * y % 3) % 2 == 0;
                default: return ((x + y) % 2 + x * y % 3) % 2 == 0;
            }
        }

        private static int Penalty(bool[,] cells)
        {
            int score = 0, dark = 0;
            for (int y = 0; y < Size; y++)
                for (int x = 0; x < Size; x++)
                {
                    bool value = cells[y, x];
                    if (value) dark++;
                    if (x > 0 && y > 0 && value == cells[y, x - 1] &&
                        value == cells[y - 1, x] && value == cells[y - 1, x - 1])
                        score += 3;
                }
            for (int axis = 0; axis < 2; axis++)
                for (int i = 0; i < Size; i++)
                {
                    int run = 0, window = 0;
                    bool previous = false;
                    for (int j = 0; j < Size; j++)
                    {
                        bool value = axis == 0 ? cells[i, j] : cells[j, i];
                        run = value == previous ? run + 1 : 1;
                        previous = value;
                        if (run >= 5) score += run == 5 ? 3 : 1;
                        window = ((window << 1) | (value ? 1 : 0)) & 0x7FF;
                        if (j >= 10 && (window == 0x05D || window == 0x5D0)) score += 40;
                    }
                }
            return score + 10 * (Math.Abs(20 * dark - 10 * Size * Size) / (Size * Size));
        }
    }
}
