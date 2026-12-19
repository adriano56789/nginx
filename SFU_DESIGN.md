# Mapeamento de Funcionalidades SFU (Selective Forwarding Unit)

O SFU é o núcleo de uma plataforma de streaming moderna, permitindo que múltiplos participantes enviem e recebam mídia de forma eficiente.

## 1. Funcionalidades Principais

### A. Gerenciamento de Sessão e Presença
- **Criação/Destruição de Salas**: Ciclo de vida da sala baseado em atividade.
- **Autenticação e Autorização**: Controle de quem pode entrar e quem pode transmitir.
- **Rastreamento de Participantes**: Lista em tempo real de quem está na sala e seu status.

### B. Gerenciamento de Fluxo (Stream Management)
- **Publicação (Publishing)**: Envio de mídia do cliente para o SFU.
- **Assinatura (Subscribing)**: Recebimento de mídia do SFU pelo cliente.
- **Negociação de SDP**: Troca de Offer/Answer para estabelecer conexões WebRTC.
- **Gerenciamento de ICE**: Candidatos para travessia de NAT.

### C. Otimização de Mídia
- **Simulcast**: Receber múltiplas qualidades do mesmo stream e entregar a mais adequada para cada assinante.
- **Adaptação Dinâmica**: Ajuste de bitrate baseado na rede do usuário.

### D. Funcionalidades de Negócio (Scenarios)
- **Sala de Transmissão (One-to-Many)**: Um host transmitindo para milhares.
- **Sala Privada (One-to-One / Small Group)**: Chamadas restritas com alta privacidade.
- **Sala de PK (Battle)**: Dois ou mais hosts transmitindo simultaneamente com interação direta e contagem de pontos.

---

## 2. Modelos de Dados (Go)

```go
type RoomType string

const (
    RoomTypeTransmission RoomType = "transmission"
    RoomTypePrivate      RoomType = "private"
    RoomTypePK           RoomType = "pk"
)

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

// SFUSession representa a conexão de um usuário
type SFUSession struct {
    ID         string         `json:"id"`
    UserID     string         `json:"user_id"`
    DisplayName string        `json:"display_name"`
    IsPublisher bool          `json:"is_publisher"`
    Streams    []*SFUStream   `json:"streams"`
}

// SFUStream representa um fluxo de mídia (Áudio/Vídeo)
type SFUStream struct {
    ID        string       `json:"id"`
    Type      string       `json:"type"` // "camera", "screen"
    Status    StreamStatus `json:"status"`
    HasAudio  bool         `json:"has_audio"`
    HasVideo  bool         `json:"has_video"`
}

// PKBattle representa uma sessão de duelo
type PKBattle struct {
    BattleID  string    `json:"battle_id"`
    HostA     string    `json:"host_a"`
    HostB     string    `json:"host_b"`
    StartTime int64     `json:"start_time"`
    Duration  int       `json:"duration"` // em segundos
}
```
