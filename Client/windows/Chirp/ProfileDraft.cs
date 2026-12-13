namespace Chirp;

// The server stores the name and picture in two separate transactions. A
// successful rename may also assign a different name after a collision.
internal sealed class ProfileDraft(string current)
{
    internal string Saved { get; private set; } = current;
    internal string Name { get; set; } = current;
    internal bool ChangedPicture { get; private set; }
    internal byte[]? Picture { get; private set; }
    internal bool NameCommitted { get; private set; }
    internal bool Changed => ChangedPicture || Name.Trim() != Saved;
    internal bool Valid => DesktopText.ValidName(Name.Trim());

    internal void Stage(byte[]? picture, bool changed = true)
    {
        Picture = picture;
        ChangedPicture = changed;
        NameCommitted = false;
    }

    internal void Synchronize(string currentName)
    {
        if (Name.Trim() == Saved) Name = currentName;
        Saved = currentName;
    }

    internal async Task Save(Func<string, Task<string>> rename, Func<byte[]?, Task> updatePicture, Action checkSession)
    {
        if (!Valid) throw new IOException("INVALID_NAME");
        checkSession();
        var requested = Name.Trim();
        if (requested != Saved)
        {
            Saved = await rename(requested);
            NameCommitted = true;
        }
        Name = Saved;
        checkSession();
        if (ChangedPicture) await updatePicture(Picture);
        Stage(null, false);
    }
}
