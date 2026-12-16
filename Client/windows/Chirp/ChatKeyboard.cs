using Windows.System;
using Windows.UI.Core;

namespace Chirp;

internal enum ChatKeyAction { PassThrough, Send, SuppressRepeat }

internal static class ChatKeyboard
{
    internal static ChatKeyAction KeyDown(VirtualKey key, CorePhysicalKeyStatus status, bool composing, Func<VirtualKey, bool> down)
    {
        // Both Return keys report Enter. The keypad's extended bit is not a modifier.
        if (key != VirtualKey.Enter || composing || down(VirtualKey.Shift) || down(VirtualKey.Control) ||
            down(VirtualKey.Menu) || down(VirtualKey.LeftWindows) || down(VirtualKey.RightWindows))
            return ChatKeyAction.PassThrough;
        return status.WasKeyDown ? ChatKeyAction.SuppressRepeat : ChatKeyAction.Send;
    }
}
