package room

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"time"

	"github.com/livekit/protocol/auth"
	"github.com/livekit/protocol/livekit"
	lksdk "github.com/livekit/server-sdk-go/v2"
	"github.com/twitchtv/twirp"
	"go.yaml.in/yaml/v4"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/privatefile"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type Service struct{ client *lksdk.RoomServiceClient }

func New(url, key, secret string) *Service {
	return &Service{client: lksdk.NewRoomServiceClient(url, key, secret)}
}

func (s *Service) RemoveParticipant(ctx context.Context, name, identity string) error {
	_, err := s.client.RemoveParticipant(ctx, &livekit.RoomParticipantIdentity{Room: name, Identity: identity})
	if twirpErr, ok := errors.AsType[twirp.Error](err); ok && twirpErr.Code() == twirp.NotFound {
		return nil
	}
	return err
}

type Issuer struct {
	APIKey    string
	APISecret string
	TTL       time.Duration
}

func LoadIssuer(db *store.Store) (Issuer, error) {
	path := filepath.Join(filepath.Dir(db.Path()), "keys", "livekit.keys")
	st, err := os.Lstat(path)
	if err != nil {
		return Issuer{}, err
	}
	if !privatefile.IsPrivate(path, st) {
		return Issuer{}, errors.New("unsafe LiveKit credentials")
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return Issuer{}, err
	}
	defer clear(data)
	var keys map[string]string
	if yaml.Unmarshal(data, &keys) != nil || len(keys) != 1 {
		return Issuer{}, errors.New("invalid LiveKit credentials")
	}
	for k, v := range keys {
		if len(k) == 32 && len(v) == 64 {
			return Issuer{k, v, time.Minute}, nil
		}
	}
	return Issuer{}, errors.New("invalid LiveKit credentials")
}

func (i Issuer) Issue(room, alias string) (string, error) {
	grant := &auth.VideoGrant{RoomJoin: true, Room: room}
	grant.SetCanPublish(true)
	grant.SetCanSubscribe(true)
	grant.SetCanPublishData(false)
	grant.SetCanPublishSources([]livekit.TrackSource{livekit.TrackSource_MICROPHONE})
	grant.SetCanUpdateOwnMetadata(false)
	return auth.NewAccessToken(i.APIKey, i.APISecret).SetIdentity(alias).SetValidFor(i.TTL).SetVideoGrant(grant).ToJWT()
}
