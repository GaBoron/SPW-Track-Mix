using System.Globalization;
using ATL;

/// <summary>
/// Reads audio metadata using ATL.NET (z440.atl.core) and normalizes it into
/// Vorbis comment entries and embedded picture payloads for RFC 9639 FLAC export.
/// </summary>
static class AudioTags
{
    private const int MaxPictureBytes = 0xFF_FFFF;
    private const int MaxTotalPictureBytes = 32 * 1024 * 1024;
    private const int MaxComments = 4096;

    static AudioTags()
    {
        Settings.UseFileNameWhenNoTitle = false;
    }

    internal readonly record struct Comment(string Key, string Value);
    internal readonly record struct Picture(int Type, string MimeType, string Description, byte[] Data);
    internal readonly record struct Snapshot(List<Comment> Comments, List<Picture> Pictures);

    internal static Snapshot Read(string path)
    {
        var track = new Track(path);
        var comments = new List<Comment>();
        var presentKeys = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        void Add(string key, string? value)
        {
            if (string.IsNullOrWhiteSpace(value) || comments.Count >= MaxComments)
                return;
            comments.Add(new Comment(key, value));
            presentKeys.Add(key);
        }

        void AddPositive(string key, int? value)
        {
            if (value is > 0)
                Add(key, value.Value.ToString(CultureInfo.InvariantCulture));
        }

        void AddDate(string key, DateTime? value, bool hasExplicitYear, int? year)
        {
            if (value.HasValue && value.Value.Year > 1)
            {
                var date = value.Value;
                if (date.Month == 1 && date.Day == 1 && !hasExplicitYear && year is > 0)
                    Add(key, year.Value.ToString(CultureInfo.InvariantCulture));
                else
                    Add(key, date.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture));
            }
            else if (year is > 0)
            {
                Add(key, year.Value.ToString(CultureInfo.InvariantCulture));
            }
        }

        Add("TITLE", track.Title);
        Add("ARTIST", track.Artist);
        Add("ALBUM", track.Album);
        Add("ALBUMARTIST", track.AlbumArtist);
        Add("COMPOSER", track.Composer);
        Add("CONDUCTOR", track.Conductor);
        Add("LYRICIST", track.Lyricist);
        Add("GENRE", track.Genre);
        AddDate("DATE", track.Date, track.Date.HasValue && (track.Date.Value.Month != 1 || track.Date.Value.Day != 1), track.Year);
        if (track.OriginalReleaseDate.HasValue && track.OriginalReleaseDate.Value.Year > 1)
            Add("ORIGINALDATE", track.OriginalReleaseDate.Value.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture));
        else if (track.OriginalReleaseYear is > 0)
            Add("ORIGINALDATE", track.OriginalReleaseYear.Value.ToString(CultureInfo.InvariantCulture));
        AddPositive("TRACKNUMBER", track.TrackNumber);
        AddPositive("TRACKTOTAL", track.TrackTotal);
        AddPositive("DISCNUMBER", track.DiscNumber);
        AddPositive("DISCTOTAL", track.DiscTotal);
        Add("COMMENT", track.Comment);
        Add("DESCRIPTION", track.Description);
        Add("CONTENTGROUP", track.Group);
        Add("PUBLISHER", track.Publisher);
        Add("COPYRIGHT", track.Copyright);
        AddPositive("BPM", (int?)Math.Round(track.BPM ?? 0));
        Add("ISRC", track.ISRC);
        Add("CATALOGNUMBER", track.CatalogNumber);
        Add("PRODUCTID", track.ProductId);
        Add("LANGUAGE", track.Language);
        Add("ENCODEDBY", track.EncodedBy);
        Add("ENCODER", track.Encoder);
        Add("ORIGINALALBUM", track.OriginalAlbum);
        Add("ORIGINALARTIST", track.OriginalArtist);
        Add("INVOLVEDPEOPLE", track.InvolvedPeople);
        Add("TITLESORT", track.SortTitle);
        Add("ARTISTSORT", track.SortArtist);
        Add("ALBUMSORT", track.SortAlbum);
        Add("ALBUMARTISTSORT", track.SortAlbumArtist);

        if (track.Lyrics is { Count: > 0 })
        {
            foreach (var lyric in track.Lyrics)
            {
                if (!string.IsNullOrWhiteSpace(lyric.UnsynchronizedLyrics))
                    Add("LYRICS", lyric.UnsynchronizedLyrics);
            }
        }

        if (track.AdditionalFields is { Count: > 0 })
        {
            foreach (var (rawKey, value) in track.AdditionalFields)
            {
                if (string.IsNullOrWhiteSpace(rawKey) || string.IsNullOrEmpty(value))
                    continue;
                if (rawKey.Equals("METADATA_BLOCK_PICTURE", StringComparison.OrdinalIgnoreCase))
                    continue;
                if (rawKey.Equals("VORBIS-VENDOR", StringComparison.OrdinalIgnoreCase))
                    continue;
                if (rawKey.StartsWith("iTun", StringComparison.OrdinalIgnoreCase))
                    continue;
                string? key = SanitizeKey(rawKey);
                if (key == null || presentKeys.Contains(key))
                    continue;
                comments.Add(new Comment(key, value));
            }
        }

        var pictures = new List<Picture>();
        long totalPictureBytes = 0;
        if (track.EmbeddedPictures is { Count: > 0 })
        {
            foreach (var pic in track.EmbeddedPictures)
            {
                var data = pic.PictureData;
                if (data == null || data.Length == 0 || data.Length > MaxPictureBytes)
                    continue;
                if (totalPictureBytes + data.Length > MaxTotalPictureBytes)
                    break;
                string mime = ResolveMimeType(pic.MimeType, data);
                int type = pic.NativePicCode >= 0 ? pic.NativePicCode : MapPictureType(pic.PicType);
                pictures.Add(new Picture(type, mime, pic.Description ?? "", data));
                totalPictureBytes += data.Length;
            }
        }

        return new Snapshot(comments, pictures);
    }

    private static int MapPictureType(PictureInfo.PIC_TYPE type) => type switch
    {
        PictureInfo.PIC_TYPE.Front => 3,
        PictureInfo.PIC_TYPE.Back => 4,
        PictureInfo.PIC_TYPE.Leaflet => 5,
        PictureInfo.PIC_TYPE.CD => 6,
        PictureInfo.PIC_TYPE.LeadArtist => 7,
        PictureInfo.PIC_TYPE.Artist => 8,
        PictureInfo.PIC_TYPE.Conductor => 9,
        PictureInfo.PIC_TYPE.Band => 10,
        PictureInfo.PIC_TYPE.Composer => 11,
        PictureInfo.PIC_TYPE.Lyricist => 12,
        PictureInfo.PIC_TYPE.RecordingLocation => 13,
        PictureInfo.PIC_TYPE.DuringRecording => 14,
        PictureInfo.PIC_TYPE.DuringPerformance => 15,
        PictureInfo.PIC_TYPE.MovieCapture => 16,
        PictureInfo.PIC_TYPE.Fishie => 17,
        PictureInfo.PIC_TYPE.Illustration => 18,
        PictureInfo.PIC_TYPE.BandLogo => 19,
        PictureInfo.PIC_TYPE.PublisherLogo => 20,
        PictureInfo.PIC_TYPE.Icon => 1,
        PictureInfo.PIC_TYPE.Generic => 0,
        _ => 3
    };

    private static string ResolveMimeType(string? reported, byte[] data)
    {
        if (!string.IsNullOrWhiteSpace(reported) && !reported.Equals("image/*", StringComparison.OrdinalIgnoreCase))
            return reported;
        if (data.Length >= 3 && data[0] == 0xFF && data[1] == 0xD8 && data[2] == 0xFF)
            return "image/jpeg";
        if (data.Length >= 8 && data[0] == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G')
            return "image/png";
        if (data.Length >= 6 && data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8')
            return "image/gif";
        if (data.Length >= 2 && data[0] == 'B' && data[1] == 'M')
            return "image/bmp";
        if (data.Length >= 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
            && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P')
            return "image/webp";
        return string.IsNullOrWhiteSpace(reported) ? "application/octet-stream" : reported;
    }

    private static string? SanitizeKey(string raw)
    {
        var candidate = raw.Trim().Replace(' ', '_').ToUpperInvariant();
        if (candidate.Length == 0)
            return null;
        foreach (char c in candidate)
        {
            if (c < 0x20 || c > 0x7D || c == '=')
                return null;
        }
        return candidate;
    }
}
