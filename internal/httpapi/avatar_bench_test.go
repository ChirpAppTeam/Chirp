package httpapi

import "testing"

func BenchmarkNormalizeAvatar(b *testing.B) {
	data := photoPNG(b)
	b.ReportAllocs()
	for b.Loop() {
		if _, err := normalizeAvatar(b.Context(), data); err != nil {
			b.Fatal(err)
		}
	}
}
