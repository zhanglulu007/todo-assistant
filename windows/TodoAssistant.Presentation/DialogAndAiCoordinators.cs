using TodoAssistant.Core.Ai;

namespace TodoAssistant.Presentation;

/// <summary>
/// S-08: Non-queueing mutual exclusion gate for WinUI ContentDialog calls.
/// If a dialog is already open, concurrent callers immediately receive null instead of crashing with COMException.
/// </summary>
public sealed class DialogConcurrencyGate
{
    private readonly SemaphoreSlim _gate = new(1, 1);

    public bool IsOpen => _gate.CurrentCount == 0;

    public async Task<T?> RunExclusiveAsync<T>(Func<Task<T>> action) where T : struct
    {
        ArgumentNullException.ThrowIfNull(action);

        if (!await _gate.WaitAsync(0).ConfigureAwait(false))
        {
            return null;
        }

        try
        {
            return await action().ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }
}

/// <summary>
/// S-07: Ensures ASR transcription results always transition back to the UI thread before updating
/// InputText and invoking ParseInputAsync(), preventing cross-thread RPC_E_WRONG_THREAD and stale-read races.
/// </summary>
public sealed class AiVoiceFlowCoordinator
{
    private readonly IUiDispatcher _dispatcher;

    public AiVoiceFlowCoordinator(IUiDispatcher dispatcher)
    {
        _dispatcher = dispatcher ?? throw new ArgumentNullException(nameof(dispatcher));
    }

    public async Task<bool> TranscribeAndParseAsync(
        byte[] wavBytes,
        Func<byte[], CancellationToken, Task<AsrTranscriptionResult>> transcribeAsync,
        Action<string> setInputTextOnUi,
        Func<Task> parseInputOnUiAsync,
        Action<string, string>? showWarningOnUi = null,
        CancellationToken cancellationToken = default)
    {
        if (wavBytes.Length <= 44)
        {
            await _dispatcher.RunOnUiAsync(() =>
            {
                showWarningOnUi?.Invoke("语音识别", "录音时间过短，未捕获到有效声音，请重试。");
                return Task.CompletedTask;
            }).ConfigureAwait(false);
            return false;
        }

        AsrTranscriptionResult asr = await transcribeAsync(wavBytes, cancellationToken).ConfigureAwait(false);
        if (string.IsNullOrWhiteSpace(asr.Text))
        {
            await _dispatcher.RunOnUiAsync(() =>
            {
                showWarningOnUi?.Invoke("语音识别", "未识别出有效文字内容，请靠近麦克风重试。");
                return Task.CompletedTask;
            }).ConfigureAwait(false);
            return false;
        }

        await _dispatcher.RunOnUiAsync(async () =>
        {
            setInputTextOnUi(asr.Text);
            await parseInputOnUiAsync().ConfigureAwait(false);
        }).ConfigureAwait(false);

        return true;
    }
}
