using System.Diagnostics;
using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;

namespace LifeLog.Collector.Windows.Sources.Recording;

/// <summary>
/// Windows 10 2004+ / Win11 WASAPI Process Loopback 캡처.
/// 외부 가상 오디오 케이블이나 커널 드라이버 없이 특정 프로세스 트리(예: Discord, KakaoTalk, Zoom)의 오디오 출력만 격리 캡처한다.
/// </summary>
public static class ProcessLoopbackCapture
{
    const string VirtualAudioDeviceProcessLoopback = "VAD\\Process_Loopback";
    const int ProcessLoopbackModeIncludeTargetProcessTree = 0;
    const int ActivationTypeProcessLoopback = 1;
    const int AudclntShareModeShared = 0;
    const uint AudclntStreamFlagsLoopback = 0x00020000;
    const uint AudclntStreamFlagsAutoConvertPcm = 0x80000000;
    const uint AudclntStreamFlagsSrcDefaultQuality = 0x08000000;
    const int VtBlob = 65;
    const int Frame = Segmenter.Frame;

    static readonly Guid IID_IAudioClient = new("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2");
    static readonly Guid IID_IAudioCaptureClient = new("C8ADBD64-E71E-48a0-A4DE-185C395CD317");

    public static int? FindTargetProcessId(IEnumerable<string> processNames)
    {
        foreach (var raw in processNames)
        {
            var name = raw.Trim();
            if (name.Length == 0) continue;
            if (name.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)) name = name[..^4];
            try
            {
                var procs = Process.GetProcessesByName(name);
                if (procs.Length > 0)
                {
                    var pid = procs.OrderByDescending(p => p.WorkingSet64).First().Id;
                    foreach (var p in procs) p.Dispose();
                    return pid;
                }
            }
            catch { }
        }
        return null;
    }

    public static void Run(int targetPid, Segmenter seg, string tag, Action<string> log, CancellationToken ct, Func<bool> reattach)
    {
        if (targetPid <= 0) throw new InvalidOperationException("대상 프로세스 PID가 유효하지 않습니다.");

        var audioClient = ActivateProcessLoopbackClient(targetPid);
        try
        {
            // 16kHz 16-bit mono PCM을 요청(AUTOCONVERTPCM으로 OS가 자동 변환)
            var wf = new WaveFormat(M4aWriter.Rate, 16, 1);
            var wfPtr = Marshal.AllocHGlobal(Marshal.SizeOf<WAVEFORMATEX>());
            try
            {
                var wfx = new WAVEFORMATEX
                {
                    wFormatTag = 1, // WAVE_FORMAT_PCM
                    nChannels = (ushort)wf.Channels,
                    nSamplesPerSec = (uint)wf.SampleRate,
                    nAvgBytesPerSec = (uint)wf.AverageBytesPerSecond,
                    nBlockAlign = (ushort)wf.BlockAlign,
                    wBitsPerSample = (ushort)wf.BitsPerSample,
                    cbSize = 0,
                };
                Marshal.StructureToPtr(wfx, wfPtr, false);
                var hrInit = audioClient.Initialize(
                    AudclntShareModeShared,
                    AudclntStreamFlagsLoopback | AudclntStreamFlagsAutoConvertPcm | AudclntStreamFlagsSrcDefaultQuality,
                    10_000_000, // 1s buffer
                    0,
                    wfPtr,
                    IntPtr.Zero);
                if (hrInit != 0) Marshal.ThrowExceptionForHR(hrInit);
            }
            finally { Marshal.FreeHGlobal(wfPtr); }

            var iidCap = IID_IAudioCaptureClient;
            var hrSvc = audioClient.GetService(ref iidCap, out var capObj);
            if (hrSvc != 0) Marshal.ThrowExceptionForHR(hrSvc);
            var capture = (IAudioCaptureClient)capObj;
            try
            {
                var hrStart = audioClient.Start();
                if (hrStart != 0) Marshal.ThrowExceptionForHR(hrStart);
                log($"[{tag}] 프로세스 루프백 대기: PID={targetPid} (16kHz mono)");

                var acc = new short[Frame];
                var accN = 0;
                long gotData = Environment.TickCount64;
                long silentClock = Environment.TickCount64;
                long checkAt = 0;

                while (!ct.IsCancellationRequested)
                {
                    if (Environment.TickCount64 - checkAt > 2000)
                    {
                        checkAt = Environment.TickCount64;
                        if (reattach()) break;
                    }

                    var drained = false;
                    while (capture.GetNextPacketSize(out var packetFrames) == 0 && packetFrames > 0)
                    {
                        var hrGet = capture.GetBuffer(out var dataPtr, out var numFrames, out var flags, out _, out _);
                        if (hrGet != 0) break;
                        try
                        {
                            var byteCount = (int)numFrames * 2;
                            var tmp = new byte[byteCount];
                            if ((flags & 2) == 0 && dataPtr != IntPtr.Zero) // AUDCLNT_BUFFERFLAGS_SILENT = 2
                                Marshal.Copy(dataPtr, tmp, 0, byteCount);

                            for (var i = 0; i < (int)numFrames; i++)
                            {
                                acc[accN++] = BitConverter.ToInt16(tmp, i * 2);
                                if (accN == Frame)
                                {
                                    seg.Push(acc);
                                    accN = 0;
                                }
                            }
                            gotData = Environment.TickCount64;
                            silentClock = gotData;
                            drained = true;
                        }
                        finally { capture.ReleaseBuffer(numFrames); }
                    }

                    var now = Environment.TickCount64;
                    if (!drained && now - gotData > 200 && now - silentClock >= 50)
                    {
                        var silence = new short[Frame];
                        while (now - silentClock >= 50) { seg.Push(silence); silentClock += 50; }
                    }
                    Thread.Sleep(10);
                }
            }
            finally
            {
                try { audioClient.Stop(); } catch { }
                if (Marshal.IsComObject(capture)) Marshal.ReleaseComObject(capture);
            }
        }
        finally
        {
            seg.Close();
            if (Marshal.IsComObject(audioClient)) Marshal.ReleaseComObject(audioClient);
        }
    }

    static IAudioClientRaw ActivateProcessLoopbackClient(int pid)
    {
        var loopbackParams = new AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS
        {
            TargetProcessId = (uint)pid,
            ProcessLoopbackMode = ProcessLoopbackModeIncludeTargetProcessTree,
        };
        var actParams = new AUDIOCLIENT_ACTIVATION_PARAMS
        {
            ActivationType = ActivationTypeProcessLoopback,
            ProcessLoopbackParams = loopbackParams,
        };
        var blobSize = Marshal.SizeOf<AUDIOCLIENT_ACTIVATION_PARAMS>();
        var blobPtr = Marshal.AllocHGlobal(blobSize);
        var propPtr = Marshal.AllocHGlobal(Marshal.SizeOf<PROPVARIANT_BLOB>());
        try
        {
            Marshal.StructureToPtr(actParams, blobPtr, false);
            var pv = new PROPVARIANT_BLOB { vt = VtBlob, cbSize = (uint)blobSize, pBlobData = blobPtr };
            Marshal.StructureToPtr(pv, propPtr, false);

            var handler = new CompletionHandler();
            var iid = IID_IAudioClient;
            var hr = ActivateAudioInterfaceAsync(VirtualAudioDeviceProcessLoopback, ref iid, propPtr, handler, out _);
            if (hr != 0) Marshal.ThrowExceptionForHR(hr);
            if (!handler.Wait(TimeSpan.FromSeconds(5)))
                throw new TimeoutException("WASAPI Process Loopback 활성화 시간 초과");
            return handler.GetClient();
        }
        finally
        {
            Marshal.FreeHGlobal(propPtr);
            Marshal.FreeHGlobal(blobPtr);
        }
    }

    [DllImport("Mmdevapi.dll", ExactSpelling = true, PreserveSig = true)]
    static extern int ActivateAudioInterfaceAsync(
        [MarshalAs(UnmanagedType.LPWStr)] string deviceInterfacePath,
        ref Guid riid,
        IntPtr activationParams,
        [MarshalAs(UnmanagedType.Interface)] IActivateAudioInterfaceCompletionHandler handler,
        out IntPtr activationOperation);

    [StructLayout(LayoutKind.Sequential)]
    struct AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS
    {
        public uint TargetProcessId;
        public int ProcessLoopbackMode;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct AUDIOCLIENT_ACTIVATION_PARAMS
    {
        public int ActivationType;
        public AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS ProcessLoopbackParams;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct PROPVARIANT_BLOB
    {
        public ushort vt, r1, r2, r3;
        public uint cbSize;
        public IntPtr pBlobData;
    }

    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    struct WAVEFORMATEX
    {
        public ushort wFormatTag, nChannels;
        public uint nSamplesPerSec, nAvgBytesPerSec;
        public ushort nBlockAlign, wBitsPerSample, cbSize;
    }

    [ComImport, Guid("41D949AB-9862-444A-80F6-C261334DA5EB"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IActivateAudioInterfaceCompletionHandler
    {
        void ActivateCompleted([MarshalAs(UnmanagedType.Interface)] IActivateAudioInterfaceAsyncOperation activateOperation);
    }

    [ComImport, Guid("72A22D78-CDE4-431D-B8CC-843A71199B6D"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IActivateAudioInterfaceAsyncOperation
    {
        void GetActivateResult(out int activateResult, [MarshalAs(UnmanagedType.IUnknown)] out object activatedInterface);
    }

    [ComImport, Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioClientRaw
    {
        int Initialize(int shareMode, uint streamFlags, long hnsBufferDuration, long hnsPeriodicity, IntPtr pFormat, IntPtr audioSessionGuid);
        int GetBufferSize(out uint numBufferFrames);
        int GetStreamLatency(out long hnsLatency);
        int GetCurrentPadding(out uint numPaddingFrames);
        int IsFormatSupported(int shareMode, IntPtr pFormat, out IntPtr ppClosestMatch);
        int GetMixFormat(out IntPtr ppDeviceFormat);
        int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
        int Start();
        int Stop();
        int Reset();
        int SetEventHandle(IntPtr eventHandle);
        int GetService(ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
    }

    [ComImport, Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioCaptureClient
    {
        int GetBuffer(out IntPtr ppData, out uint numFramesToRead, out uint dwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
        int ReleaseBuffer(uint numFramesRead);
        int GetNextPacketSize(out uint pNumFramesInNextPacket);
    }

    sealed class CompletionHandler : IActivateAudioInterfaceCompletionHandler
    {
        readonly ManualResetEventSlim _done = new(false);
        int _hr;
        object? _iface;

        public void ActivateCompleted(IActivateAudioInterfaceAsyncOperation activateOperation)
        {
            activateOperation.GetActivateResult(out _hr, out _iface);
            _done.Set();
        }

        public bool Wait(TimeSpan timeout) => _done.Wait(timeout);

        public IAudioClientRaw GetClient()
        {
            if (_hr != 0) Marshal.ThrowExceptionForHR(_hr);
            return (IAudioClientRaw)(_iface ?? throw new InvalidOperationException("Process loopback interface null"));
        }
    }
}
