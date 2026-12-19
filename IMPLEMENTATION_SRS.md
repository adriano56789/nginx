# Guia de Implementação SFU com SRS

Este documento descreve como implementar os cenários de Sala de Transmissão, Sala Privada e Sala de PK utilizando o SRS (Simple Realtime Server) como SFU.

## 1. Sala de Transmissão (Live Streaming Tradicional)
**Cenário**: 1 Host (Publicador) -> N Visualizadores (Assinantes).

### Fluxo de Implementação:
1. **Configuração do SRS**: Use a stack WebRTC para ingestão e distribuição.
2. **Publicação**:
   - O Host envia um `SDP Offer` via HTTP API para o SRS.
   - O SRS responde com um `SDP Answer`.
   - O Host inicia o streaming via WebRTC (UDP).
3. **Distribuição**:
   - Os visualizadores podem consumir via WebRTC (baixa latência) ou HLS/HTTP-FLV (escala massiva).
   - Para WebRTC, o cliente solicita o stream via API de `play`.

### Exemplo de URL de Conexão (SDK SRS):
```javascript
// Publicar
sdk.publish('webrtc://dominio.com/live/stream_id');
// Assistir
sdk.play('webrtc://dominio.com/live/stream_id');
```

---

## 2. Sala Privada (One-to-One / Chamada Segura)
**Cenário**: Comunicação direta entre dois usuários com controle de acesso rigoroso.

### Implementação com Sinalização:
1. **Token de Acesso**: Antes de conectar ao SRS, o backend deve validar o `token` de ambos os usuários.
2. **Namespace Dedicado**: Use um `app` ou `stream` name único e imprevisível.
   - Ex: `webrtc://dominio.com/private/ROOM_UUID_USER1_USER2`
3. **Controle de Hook**: No SRS, configure o `http_hooks` para validar `on_publish` e `on_play`.
   - O SRS chamará seu backend para verificar se aquele `stream_id` é permitido para aquele usuário.

### Configuração `srs.conf`:
```conf
vhost __defaultVhost__ {
    http_hooks {
        enabled on;
        on_publish http://api.seu-backend.com/v1/srs/check-auth;
        on_play http://api.seu-backend.com/v1/srs/check-auth;
    }
}
```

---

## 3. Sala de PK (Battle / Multi-Host)
**Cenário**: Dois Hosts aparecendo simultaneamente para as duas audiências.

### Arquitetura de Mixagem vs. Lado do Cliente:
Existem duas formas principais de implementar PK no SRS:

#### A. Multi-Stream (Lado do Cliente - Recomendado para Baixa Latência)
1. **Publishing**: Host A publica `stream_A`, Host B publica `stream_B`.
2. **Subscription**: 
   - A audiência do Host A assina `stream_A` e `stream_B`.
   - A audiência do Host B assina `stream_B` e `stream_A`.
3. **Layout**: O player no frontend renderiza os dois elementos `<video>` lado a lado.

#### B. MCU / Mixagem (Lado do Servidor)
1. Use o **SRS Transcoder** ou FFmpeg externo para ler os dois streams e criar um novo stream composto.
2. **Comando FFmpeg Sugerido**:
   ```bash
   ffmpeg -i rtmp://localhost/live/host_a -i rtmp://localhost/live/host_b \
   -filter_complex "[0:v][1:v]hstack=inputs=2[v]" \
   -map "[v]" -f flv rtmp://localhost/live/pk_battle_id
   ```

### Lógica de Sincronização:
- Use o servidor de sinalização (este projeto Go) para notificar o Host B que o Host A aceitou o PK.
- Envie o `stream_id` do oponente via mensagem de `control`.

---

## 4. Integração com o Signaling Server (Este Projeto)

Para suportar esses modelos, o `main.go` deve ser estendido para incluir o `RoomType` na mensagem de `join`.

### Exemplo de Mensagem de Join:
```json
{
  "tid": "123",
  "msg": {
    "action": "join",
    "room": "sala_pk_001",
    "display": "Host_A",
    "type": "pk" 
  }
}
```

O servidor então pode aplicar regras específicas, como limitar a 2 publicadores em salas de PK.
