using System.Globalization;
using System.Text.Json.Nodes;

namespace Chirp;

internal enum RoomFilter { All, InUse, Available, WithoutPassword }

internal readonly record struct RoomCapacity(int Joined, long Waiting, long Total, bool HoldsPlace)
{
    internal long Occupied => Joined + Waiting;
    internal long Available => Math.Max(0, Total - Occupied);
    internal bool CanRequest => HoldsPlace || Available > 0;
    internal static RoomCapacity From(JsonNode room) =>
        new(room.List("members").Count, room.Num("waiting"), room.Num("capacity"), room.Bool("hasPlace"));
}

internal sealed record RoomResult(JsonNode Room, string[] Members, RoomCapacity Capacity)
{
    internal string Id => Room.Str("room");
    internal static RoomResult[] Search(JsonArray rooms, string search, RoomFilter filter, CultureInfo culture)
    {
        var term = search.Trim();
        bool Match(string text) => culture.CompareInfo.IndexOf(text, term,
            CompareOptions.IgnoreCase | CompareOptions.IgnoreNonSpace | CompareOptions.IgnoreWidth) >= 0;
        var result = new List<RoomResult>();
        foreach (var room in rooms.OfType<JsonNode>())
        {
            var capacity = RoomCapacity.From(room);
            if (filter == RoomFilter.InUse && capacity.Occupied == 0 ||
                filter == RoomFilter.Available && !capacity.CanRequest ||
                filter == RoomFilter.WithoutPassword && room.Bool("password")) continue;
            var members = room.Rows("members").Select(m => m.Str("name")).ToArray();
            if (term != "")
            {
                var hits = members.Where(Match).ToArray();
                if (hits.Length > 0) members = hits;
                else if (!Match(room.Str("name")) && !Match(room.Str("description")) &&
                    !room.Str("room").Contains(term, StringComparison.OrdinalIgnoreCase)) continue;
            }
            result.Add(new(room, members, capacity));
        }
        return result.ToArray();
    }

    internal static string Select(RoomResult[] rows, string selected, string active) =>
        (rows.FirstOrDefault(x => x.Id == selected) ?? rows.FirstOrDefault(x => x.Id == active) ??
         rows.FirstOrDefault(x => x.Room.Bool("default")) ?? rows.FirstOrDefault())?.Id ?? "";
}
