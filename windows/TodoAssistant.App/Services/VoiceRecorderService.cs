using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;

namespace TodoAssistant.App.Services;

/// <summary>
/// Pure Win32 winmm.dll (waveIn*) microphone recorder capturing 16,000 Hz, 16-bit signed PCM, mono
/// directly into an in-memory standard 44-byte RIFF/WAVE byte array with live audio level metering
/// and automatic 120-second duration cap.
/// </summary>
public sealed class VoiceRecorderService : IDisposable
{
    public const int SampleRate = 16_000;
    public const short Channels = 1;
    public const short BitsPerSample = 16;
    public const int MaxDurationSeconds = 120;

    private const int BytesPerSample = BitsPerSample / 8;
    private const int BytesPerSecond = SampleRate * Channels * BytesPerSample; // 32,000 B/s
    private const int MaxPcmBytes = BytesPerSecond * MaxDurationSeconds; // 3,840,000 B (< 4 MiB)
    private const int BufferCount = 4;
    private const int ChunkBytes = BytesPerSecond / 10; // 100 ms per chunk (3,200 B)

    private const uint WaveMapper = 0xFFFFFFFF;
    private const ushort WaveFormatPcm = 1;
    private const uint CallbackEvent = 0x00050000;
    private const uint WhdrDone = 0x00000001;
    private const uint MmSysErrNoError = 0;

    private readonly Lock _sync = new();
    private IntPtr _hWaveIn;
    private AutoResetEvent? _bufferEvent;
    private Thread? _captureThread;
    private IntPtr[] _headerPtrs = [];
    private IntPtr[] _dataPtrs = [];
    private MemoryStream? _pcmStream;
    private Stopwatch? _stopwatch;
    private volatile bool _isRecording;
    private bool _disposed;

    public bool IsRecording => _isRecording;

    public TimeSpan Elapsed => _stopwatch?.Elapsed ?? TimeSpan.Zero;

    /// <summary>
    /// Normalized live microphone volume level in range 0.0..1.0.
    /// </summary>
    public event EventHandler<double>? AudioLevelChanged;

    /// <summary>
    /// Raised on a background thread if recording reaches the 120-second limit and stops automatically.
    /// </summary>
    public event EventHandler<byte[]>? AutoStopped;

    public void Start()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);

        lock (_sync)
        {
            if (_isRecording)
            {
                return;
            }

            if (waveInGetNumDevs() == 0)
            {
                throw new InvalidOperationException("未检测到可用的麦克风设备，请检查麦克风连接或 Windows 麦克风隐私权限。");
            }

            var format = new WAVEFORMATEX
            {
                wFormatTag = WaveFormatPcm,
                nChannels = (ushort)Channels,
                nSamplesPerSec = SampleRate,
                wBitsPerSample = (ushort)BitsPerSample,
                nBlockAlign = (ushort)(Channels * BytesPerSample),
                nAvgBytesPerSec = BytesPerSecond,
                cbSize = 0
            };

            _bufferEvent = new AutoResetEvent(false);
            IntPtr eventHandle = _bufferEvent.SafeWaitHandle.DangerousGetHandle();

            uint openRes = waveInOpen(
                out _hWaveIn,
                WaveMapper,
                ref format,
                eventHandle,
                IntPtr.Zero,
                CallbackEvent);

            if (openRes != MmSysErrNoError || _hWaveIn == IntPtr.Zero)
            {
                CleanupHandlesUnsafe();
                throw new InvalidOperationException($"无法打开麦克风录音设备（WinMM 错误码：{openRes}），请检查麦克风权限或是否被其他程序独占。");
            }

            try
            {
                _pcmStream = new MemoryStream(capacity: BytesPerSecond * 15);
                _headerPtrs = new IntPtr[BufferCount];
                _dataPtrs = new IntPtr[BufferCount];
                int hdrSize = Marshal.SizeOf<WAVEHDR>();

                for (int i = 0; i < BufferCount; i++)
                {
                    IntPtr dataPtr = Marshal.AllocHGlobal(ChunkBytes);
                    IntPtr hdrPtr = Marshal.AllocHGlobal(hdrSize);
                    _dataPtrs[i] = dataPtr;
                    _headerPtrs[i] = hdrPtr;

                    var hdr = new WAVEHDR
                    {
                        lpData = dataPtr,
                        dwBufferLength = ChunkBytes,
                        dwBytesRecorded = 0,
                        dwUser = (IntPtr)i,
                        dwFlags = 0,
                        dwLoops = 0,
                        lpNext = IntPtr.Zero,
                        reserved = IntPtr.Zero
                    };
                    Marshal.StructureToPtr(hdr, hdrPtr, fDeleteOld: false);

                    uint prepRes = waveInPrepareHeader(_hWaveIn, hdrPtr, (uint)hdrSize);
                    if (prepRes != MmSysErrNoError)
                    {
                        throw new InvalidOperationException($"初始化录音缓冲区失败（WinMM 错误码：{prepRes}）。");
                    }

                    uint addRes = waveInAddBuffer(_hWaveIn, hdrPtr, (uint)hdrSize);
                    if (addRes != MmSysErrNoError)
                    {
                        throw new InvalidOperationException($"提交录音缓冲区失败（WinMM 错误码：{addRes}）。");
                    }
                }

                uint startRes = waveInStart(_hWaveIn);
                if (startRes != MmSysErrNoError)
                {
                    throw new InvalidOperationException($"启动麦克风录音失败（WinMM 错误码：{startRes}）。");
                }

                _stopwatch = Stopwatch.StartNew();
                Interlocked.Exchange(ref _stopClaimed, 0);
                _isRecording = true;

                _captureThread = new Thread(CaptureLoop)
                {
                    IsBackground = true,
                    Name = "TodoAssistant.VoiceCapture"
                };
                _captureThread.Start();
            }
            catch
            {
                _isRecording = false;
                CleanupHandlesUnsafe();
                throw;
            }
        }
    }

    private int _stopClaimed;

    public Task<byte[]> StopAndGetWavAsync() => Task.Run(StopAndGetWav);

    public Task CancelAsync() => Task.Run(Cancel);

    public byte[] StopAndGetWav()
    {
        if (Interlocked.CompareExchange(ref _stopClaimed, 1, 0) != 0)
        {
            return [];
        }

        Thread? threadToJoin;
        lock (_sync)
        {
            if (!_isRecording && _hWaveIn == IntPtr.Zero)
            {
                return [];
            }

            _isRecording = false;
            _bufferEvent?.Set();
            if (_hWaveIn != IntPtr.Zero)
            {
                _ = waveInStop(_hWaveIn);
                _ = waveInReset(_hWaveIn);
            }

            threadToJoin = _captureThread;
            _captureThread = null;
        }

        if (threadToJoin is not null && threadToJoin != Thread.CurrentThread)
        {
            threadToJoin.Join(TimeSpan.FromSeconds(2));
        }

        byte[] wav;
        lock (_sync)
        {
            DrainCompletedBuffersUnsafe(requeue: false);
            byte[] pcm = _pcmStream?.ToArray() ?? [];
            _stopwatch?.Stop();
            CleanupHandlesUnsafe();
            wav = BuildWavFile(pcm);
        }

        AudioLevelChanged?.Invoke(this, 0.0);
        return wav;
    }

    public void Cancel()
    {
        // S-12: Cancel cleans up native waveIn handles directly without allocating/building a 3.84 MB WAV buffer.
        if (Interlocked.CompareExchange(ref _stopClaimed, 1, 0) != 0)
        {
            return;
        }

        Thread? threadToJoin;
        lock (_sync)
        {
            _isRecording = false;
            _bufferEvent?.Set();
            if (_hWaveIn != IntPtr.Zero)
            {
                _ = waveInStop(_hWaveIn);
                _ = waveInReset(_hWaveIn);
            }

            threadToJoin = _captureThread;
            _captureThread = null;
        }

        if (threadToJoin is not null && threadToJoin != Thread.CurrentThread)
        {
            threadToJoin.Join(TimeSpan.FromSeconds(2));
        }

        lock (_sync)
        {
            _stopwatch?.Stop();
            CleanupHandlesUnsafe();
        }

        AudioLevelChanged?.Invoke(this, 0.0);
    }

    private void CaptureLoop()
    {
        bool hitLimit = false;
        while (_isRecording)
        {
            AutoResetEvent? ev = _bufferEvent;
            if (ev is null)
            {
                break;
            }

            ev.WaitOne(100);
            if (!_isRecording)
            {
                break;
            }

            double? level = null;
            lock (_sync)
            {
                if (!_isRecording)
                {
                    break;
                }

                level = DrainCompletedBuffersUnsafe(requeue: true);
                if ((_stopwatch is not null && _stopwatch.Elapsed.TotalSeconds >= MaxDurationSeconds) ||
                    (_pcmStream is not null && _pcmStream.Length >= MaxPcmBytes))
                {
                    hitLimit = true;
                    _isRecording = false;
                }
            }

            if (level.HasValue)
            {
                AudioLevelChanged?.Invoke(this, level.Value);
            }
        }

        if (hitLimit && Interlocked.CompareExchange(ref _stopClaimed, 1, 0) == 0)
        {
            byte[] wav;
            lock (_sync)
            {
                if (_hWaveIn != IntPtr.Zero)
                {
                    _ = waveInStop(_hWaveIn);
                    _ = waveInReset(_hWaveIn);
                }

                DrainCompletedBuffersUnsafe(requeue: false);
                byte[] pcm = _pcmStream?.ToArray() ?? [];
                _stopwatch?.Stop();
                CleanupHandlesUnsafe();
                wav = BuildWavFile(pcm);
            }

            AudioLevelChanged?.Invoke(this, 0.0);
            AutoStopped?.Invoke(this, wav);
        }
    }

    private double? DrainCompletedBuffersUnsafe(bool requeue)
    {
        if (_hWaveIn == IntPtr.Zero || _pcmStream is null)
        {
            return null;
        }

        double? latestLevel = null;
        int hdrSize = Marshal.SizeOf<WAVEHDR>();
        byte[]? scratch = null;

        for (int i = 0; i < _headerPtrs.Length; i++)
        {
            IntPtr hdrPtr = _headerPtrs[i];
            if (hdrPtr == IntPtr.Zero)
            {
                continue;
            }

            WAVEHDR hdr = Marshal.PtrToStructure<WAVEHDR>(hdrPtr);
            if ((hdr.dwFlags & WhdrDone) == 0)
            {
                continue;
            }

            int recorded = (int)Math.Min(hdr.dwBytesRecorded, (uint)ChunkBytes);
            if (recorded > 0 && hdr.lpData != IntPtr.Zero)
            {
                scratch ??= new byte[ChunkBytes];
                Marshal.Copy(hdr.lpData, scratch, 0, recorded);

                int remainingAllowance = (int)Math.Max(0, MaxPcmBytes - _pcmStream.Length);
                int toWrite = Math.Min(recorded, remainingAllowance);
                if (toWrite > 0)
                {
                    _pcmStream.Write(scratch, 0, toWrite);
                }

                latestLevel = ComputeNormalizedRmsLevel(scratch, recorded);
            }

            if (requeue && _isRecording && _pcmStream.Length < MaxPcmBytes)
            {
                hdr.dwBytesRecorded = 0;
                hdr.dwFlags &= ~WhdrDone;
                Marshal.StructureToPtr(hdr, hdrPtr, fDeleteOld: false);
                _ = waveInAddBuffer(_hWaveIn, hdrPtr, (uint)hdrSize);
            }
        }

        return latestLevel;
    }

    private void CleanupHandlesUnsafe()
    {
        int hdrSize = Marshal.SizeOf<WAVEHDR>();

        if (_hWaveIn != IntPtr.Zero)
        {
            // S-12: Always stop & reset waveIn before unpreparing/freeing buffers so the driver never writes to freed memory on partial init failure.
            _ = waveInStop(_hWaveIn);
            _ = waveInReset(_hWaveIn);

            for (int i = 0; i < _headerPtrs.Length; i++)
            {
                if (_headerPtrs[i] != IntPtr.Zero)
                {
                    _ = waveInUnprepareHeader(_hWaveIn, _headerPtrs[i], (uint)hdrSize);
                }
            }

            _ = waveInClose(_hWaveIn);
            _hWaveIn = IntPtr.Zero;
        }

        for (int i = 0; i < _headerPtrs.Length; i++)
        {
            if (_headerPtrs[i] != IntPtr.Zero)
            {
                Marshal.FreeHGlobal(_headerPtrs[i]);
                _headerPtrs[i] = IntPtr.Zero;
            }
        }

        for (int i = 0; i < _dataPtrs.Length; i++)
        {
            if (_dataPtrs[i] != IntPtr.Zero)
            {
                Marshal.FreeHGlobal(_dataPtrs[i]);
                _dataPtrs[i] = IntPtr.Zero;
            }
        }

        _headerPtrs = [];
        _dataPtrs = [];

        _pcmStream?.Dispose();
        _pcmStream = null;

        _bufferEvent?.Dispose();
        _bufferEvent = null;
    }

    private static double ComputeNormalizedRmsLevel(byte[] pcmBytes, int byteCount)
    {
        int sampleCount = byteCount / 2;
        if (sampleCount <= 0)
        {
            return 0.0;
        }

        double sumSq = 0;
        for (int i = 0; i + 1 < byteCount; i += 2)
        {
            short sample = (short)(pcmBytes[i] | (pcmBytes[i + 1] << 8));
            double norm = sample / 32768.0;
            sumSq += norm * norm;
        }

        double rms = Math.Sqrt(sumSq / sampleCount);
        // Gentle boost so normal speech visibly animates the meter
        return Math.Clamp(rms * 3.5, 0.0, 1.0);
    }

    /// <summary>
    /// Wraps raw 16kHz 16-bit mono signed PCM bytes in a standard 44-byte RIFF/WAVE header.
    /// </summary>
    public static byte[] BuildWavFile(byte[] pcmBytes)
    {
        int dataLength = pcmBytes.Length;
        byte[] wav = new byte[44 + dataLength];
        using var ms = new MemoryStream(wav);
        using var bw = new BinaryWriter(ms, Encoding.ASCII, leaveOpen: true);

        bw.Write(Encoding.ASCII.GetBytes("RIFF"));
        bw.Write(36 + dataLength);
        bw.Write(Encoding.ASCII.GetBytes("WAVE"));
        bw.Write(Encoding.ASCII.GetBytes("fmt "));
        bw.Write(16); // Subchunk1Size for PCM
        bw.Write((ushort)WaveFormatPcm);
        bw.Write((ushort)Channels);
        bw.Write(SampleRate);
        bw.Write(BytesPerSecond);
        bw.Write((ushort)(Channels * BytesPerSample));
        bw.Write((ushort)BitsPerSample);
        bw.Write(Encoding.ASCII.GetBytes("data"));
        bw.Write(dataLength);
        if (dataLength > 0)
        {
            bw.Write(pcmBytes);
        }

        return wav;
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        Cancel();
    }

    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    private struct WAVEFORMATEX
    {
        public ushort wFormatTag;
        public ushort nChannels;
        public uint nSamplesPerSec;
        public uint nAvgBytesPerSec;
        public ushort nBlockAlign;
        public ushort wBitsPerSample;
        public ushort cbSize;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WAVEHDR
    {
        public IntPtr lpData;
        public uint dwBufferLength;
        public uint dwBytesRecorded;
        public IntPtr dwUser;
        public uint dwFlags;
        public uint dwLoops;
        public IntPtr lpNext;
        public IntPtr reserved;
    }

    [DllImport("winmm.dll")]
    private static extern uint waveInGetNumDevs();

    [DllImport("winmm.dll")]
    private static extern uint waveInOpen(
        out IntPtr phwi,
        uint uDeviceID,
        ref WAVEFORMATEX lpFormat,
        IntPtr dwCallback,
        IntPtr dwInstance,
        uint fdwOpen);

    [DllImport("winmm.dll")]
    private static extern uint waveInPrepareHeader(IntPtr hwi, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    private static extern uint waveInUnprepareHeader(IntPtr hwi, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    private static extern uint waveInAddBuffer(IntPtr hwi, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    private static extern uint waveInStart(IntPtr hwi);

    [DllImport("winmm.dll")]
    private static extern uint waveInStop(IntPtr hwi);

    [DllImport("winmm.dll")]
    private static extern uint waveInReset(IntPtr hwi);

    [DllImport("winmm.dll")]
    private static extern uint waveInClose(IntPtr hwi);
}
