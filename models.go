package main

import "time"

// RoomType define o tipo de sala e seu comportamento
type RoomType string

const (
	RoomTypeTransmission RoomType = "transmission"
	RoomTypePrivate      RoomType = "private"
	RoomTypePK           RoomType = "pk"
)

// StreamStatus representa o estado atual de um fluxo de mídia
type StreamStatus string

const (
	StreamStatusActive   StreamStatus = "active"
	StreamStatusInactive StreamStatus = "inactive"
)

// SFURoom representa o estado de uma sala no SFU
type SFURoom struct {
	ID           string                  `json:"id"`
	Type         RoomType                `json:"type"`
	Metadata     map[string]interface{}  `json:"metadata"`
	Participants map[string]*SFUSession  `json:"participants"`
	CreatedAt    int64                   `json:"created_at"`
}

// SFUSession representa a conexão de um usuário e seus metadados
type SFUSession struct {
	ID          string       `json:"id"`
	UserID      string       `json:"user_id"`
	DisplayName string       `json:"display_name"`
	IsPublisher bool         `json:"is_publisher"`
	Streams     []*SFUStream `json:"streams"`
	JoinedAt    time.Time    `json:"joined_at"`
}

// SFUStream representa um fluxo de mídia (Áudio/Vídeo) individual
type SFUStream struct {
	ID        string       `json:"id"`
	Type      string       `json:"type"` // "camera", "screen", "mic"
	Status    StreamStatus `json:"status"`
	HasAudio  bool         `json:"has_audio"`
	HasVideo  bool         `json:"has_video"`
	Bitrate   int          `json:"bitrate"` // kbps
}

// PKBattle representa os dados de uma sessão de duelo entre dois hosts
type PKBattle struct {
	BattleID  string    `json:"battle_id"`
	HostA     string    `json:"host_a"`
	HostB     string    `json:"host_b"`
	StartTime time.Time `json:"start_time"`
	Duration  int       `json:"duration"` // segundos
	ScoreA    int       `json:"score_a"`
	ScoreB    int       `json:"score_b"`
}

// NewSFURoom cria uma nova instância de sala
func NewSFURoom(id string, roomType RoomType) *SFURoom {
	return &SFURoom{
		ID:           id,
		Type:         roomType,
		Participants: make(map[string]*SFUSession),
		CreatedAt:    time.Now().Unix(),
		Metadata:     make(map[string]interface{}),
	}
}
