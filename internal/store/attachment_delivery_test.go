package store

import (
	"strings"
	"testing"
	"time"
)

func TestAttachmentDeadlineWinsOverLastDeparture(t *testing.T) {
	for _, tc := range []struct {
		name  string
		delta int64
		end   string
		want  AttachmentState
	}{
		{"before deadline", 60, "leave", AttachmentDelivered},
		{"at deadline", 0, "leave", AttachmentExpired},
		{"past deadline", -1, "leave", AttachmentExpired},
		{"disconnect grace", 0, "disconnect", AttachmentExpired},
		{"restart", 0, "restart", AttachmentExpired},
		{"restart while valid", 60, "restart", AttachmentDelivered},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx := t.Context()
			s := openTestStore(t)
			people := roomMembers(t, s, 2)
			var entries [2]string
			end := time.Now().Add(time.Minute)
			for i, m := range people {
				entries[i] = reservePlace(t, s, m)
				requireOK(t, s.AdmitRound(ctx, DefaultRoomID, roomPlaces(t, s), end))
			}
			identity := AdmissionIdentity(people[1], entries[1])
			id, digest := strings.Repeat("d", 32), strings.Repeat("a", 96)
			recipients := map[string]AttachmentRecipient{identity: {Device: people[1].Device, Online: true}}
			a, err := s.CreateAttachment(ctx, people[0], DefaultRoomID, entries[0], id, 64, digest, recipients, end)
			requireOK(t, err)
			_, err = s.AdvanceAttachment(ctx, a, digest)
			requireOK(t, err)
			_, err = s.SetAttachmentState(ctx, people[0], DefaultRoomID, entries[0], id, AttachmentCompleted)
			requireOK(t, err)
			_, err = s.db.Exec("UPDATE room_attachments SET expires_at=unixepoch()+? WHERE id=?", tc.delta, id)
			requireOK(t, err)
			check := func() {
				t.Helper()
				list, err := s.AttachmentCatalog(ctx, people[0], DefaultRoomID, entries[0], id)
				requireOK(t, err)
				if len(list) != 1 || list[0].State != tc.want || list[0].Delivery == nil || *list[0].Delivery != (DeliverySummary{Skipped: 1}) {
					t.Fatalf("catalog disagrees with %s and one skipped delivery: %+v", tc.want, list)
				}
			}
			if tc.delta <= 0 {
				check()
			}
			switch tc.end {
			case "restart":
				requireOK(t, s.ResetRuntime(ctx))
			case "leave":
				_, err = s.Leave(ctx, people[1], DefaultRoomID, entries[1])
				requireOK(t, err)
				_, err = s.ReconcileAttachments(ctx)
				requireOK(t, err)
				check()
			case "disconnect":
				_, err = s.SkipAttachmentRecipients(ctx, []string{identity})
				requireOK(t, err)
				check()
			}
			var state AttachmentState
			requireOK(t, s.db.QueryRow("SELECT state FROM room_attachments WHERE id=?", id).Scan(&state))
			if state != tc.want {
				t.Fatal("persisted", state, "want", tc.want)
			}
		})
	}
}
