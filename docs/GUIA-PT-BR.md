# Guia completo em português: óculos Ray-Ban Meta + seu agente Hermes

Este guia junta tudo o que aprendemos colocando este projeto para funcionar de verdade,
num Ray-Ban Meta Wayfarer com um celular Samsung (Android) e um notebook Linux.
A ideia é simples: você não precisar passar pelos mesmos tropeços que nós passamos.

Leia na ordem. Cada passo depende do anterior.

---

## 1. Como funciona

```
Óculos Ray-Ban Meta
   │  Bluetooth (kit DAT da Meta)
   ▼
Celular Android, app "Hermes Meta Glasses" (ai.hermes.glasses)
   │  Tailscale (rede privada; nada fica exposto na internet)
   ▼
Seu computador
   ├─ live_relay.py  (porta 8791)  voz ao vivo: Gemini Live ouve e fala
   │       └─ ferramenta ask_agent ──► Hermes Agent (API local 127.0.0.1:8642)
   └─ server.py      (porta 8788)  ponte: teste, perguntas digitadas, transcrição de reserva
```

- **Quem ouve e fala é o Gemini Live.** Ele responde rápido (a voz começa cerca de 1,3 s depois
  que você para de falar). Quando o pedido precisa do seu agente (agenda, tarefas, arquivos,
  qualquer coisa "sua"), o Gemini chama a ferramenta `ask_agent`, o Hermes responde e o Gemini
  lê a resposta. Isso soma uns 2,5 a 3,5 s.
- **O microfone é o dos óculos**, pelo canal de voz do Bluetooth (o mesmo de uma ligação).
  Por isso o volume dos óculos é o **volume de chamada** do celular, não o de mídia.
- **O celular só fala com o seu computador pelo Tailscale.** O app recusa `http://` para
  qualquer endereço que não seja do Tailscale (100.64.0.0/10) ou local.

---

## 2. O que você precisa

**Hardware**
- Óculos Ray-Ban Meta (testado no Wayfarer) com firmware em dia.
- Celular Android com o app **Meta AI** pareado aos óculos.
- Um computador que fica ligado enquanto você usa os óculos (Linux ou Mac).

**Contas**
- Conta Meta dos óculos (a mesma do app Meta AI).
- Conta na **Meta Wearables Developer Center** (é gratuita, mas exige verificação de identidade; veja o passo 3).
- Conta no **Tailscale** (gratuita), no computador e no celular.
- Chave do **Google AI Studio** (`GEMINI_API_KEY`) para o Gemini Live. Confira a cota do seu plano.

**Software no computador**
- [Hermes Agent](https://github.com/NousResearch/hermes-agent) instalado e funcionando.
- Python 3.11+.
- Para compilar o app: JDK 17 e Android SDK 36 (`cmdline-tools`, `platform-tools`).

---

## 3. Passo 1: virar desenvolvedor da Meta e ligar o Modo Desenvolvedor

Sem isto, o app não conecta aos óculos. É a parte mais chata, então vá com calma.

> **Mudou em dezembro de 2026.** Antes, bastava ligar o Modo Desenvolvedor no app Meta AI.
> Agora a Meta exige uma **conta de desenvolvedor verificada** ligada à conta dos óculos.
> Se aparecer "O modo de desenvolvedor precisa de uma conta verificada", é isso.

### 3.1 Criar a conta de desenvolvedor (no computador)
1. Abra **wearables.developer.meta.com** e clique em **Register**.
   - Clique no botão. Se você colar direto o endereço da página de cadastro, aparece
     "This Page Isn't Available", porque o cadastro precisa começar pelo clique.
2. O cadastro cria uma **conta Meta gerenciada** (em `work.meta.com`), separada da sua conta normal.
   Fluxo: e-mail → código que chega por e-mail → nome, data de nascimento e senha → organização → revisão.
   - Use nome e data **iguais aos do seu documento**. A verificação vai conferir.
3. Da próxima vez, o login é em **work.meta.com/login**. Não cadastre de novo.

### 3.2 Verificar a identidade
1. Na Developer Center: **Settings → Verification**. Há duas opções: empresa (Business) ou
   pessoa física (Individual).
2. A **Individual** pede documento com foto e selfie (feita pela Persona).
   O botão "Verify my identity" abre um link que **precisa de câmera**: abra no celular,
   escolha o país, fotografe o documento e faça a selfie.
3. Volte à página de verificação e confira **Verified**.

> Ficar "Verified" ainda **não** libera o Modo Desenvolvedor. Falta o passo seguinte.

### 3.3 Ligar a conta de desenvolvedor à conta dos óculos
1. Na Developer Center: **Settings → Members → Connect**.
2. Digite o e-mail da **conta Meta dos óculos** e clique em **Get link**.
   Sai um link do tipo `wearables.meta.com/devmode/claim/<id>/`.
3. **Abra esse link no celular**, logado na conta dos óculos.
   - Se der "Ocorreu um erro. Feche e abra a janela do seu navegador novamente", o problema é o
     retorno do login, não o link. Abra o mesmo link numa **aba anônima do Chrome** e faça login de novo.
   - Se der "Este link é para outra conta", você está logado com a conta errada.
   - Deu certo quando aparece **"Você está conectado(a). Agora ative o modo de desenvolvedor no app Meta AI"**.
4. A Developer Center pode continuar mostrando **Pending** por um tempo. A tela do passo 3 é a prova que vale.
   Se precisar de um link novo: **Manage → Cancel invitation** e gere outro.

### 3.4 Ligar o Modo Desenvolvedor no app Meta AI (no celular)
1. Meta AI → **Configurações → Informações do app**. (Não existe "Sobre".)
2. Toque **5 vezes** na versão do app e toque em **Habilitar**.
3. Com os óculos no rosto, toque em **Instalar** ao lado do nome dos óculos.
   Isso instala nos óculos a parte do kit DAT que o nosso app usa.

### 3.5 Credenciais do app
Em Modo Desenvolvedor, o app funciona com o ID e o token de teste `0`, que já são o padrão.
Para usar os seus, crie o arquivo `android/local.properties` (ele não vai para o git):

```properties
sdk.dir=/caminho/para/Android/Sdk
mwdat_application_id=seu_application_id
mwdat_client_token=seu_client_token
```

O aviso "Failed to read metadata ... APPLICATION_ID/CLIENT_TOKEN" com o token `0` é inofensivo.

---

## 4. Passo 2: preparar o computador

### 4.1 Tailscale
Instale e entre na mesma conta no computador e no celular. Anote o IP do computador:

```sh
tailscale ip -4      # algo como 100.x.y.z
```

### 4.2 API do Hermes (só local)
No `config.yaml` do seu perfil Hermes, ligue a API **só no 127.0.0.1**:

```yaml
platforms:
  api_server:
    enabled: true
    host: 127.0.0.1
    port: 8642
```

Defina a chave da API no `.env` do Hermes e reinicie o gateway (`hermes gateway`).
O Hermes nunca precisa ficar visível no Tailscale. Só a ponte e o relay ficam.

### 4.3 O arquivo `.env` do projeto
Gere com o script (ele cria uma `BRIDGE_API_KEY` aleatória e já coloca o IP do Tailscale):

```sh
export HERMES_API_KEY='a-mesma-chave-da-api-do-hermes'
./scripts/configure_target.py --bridge-host 100.x.y.z
```

Depois confira o `.env` (modelo completo em `.env.example`). Os campos que importam:

| Campo | O que é |
|--|--|
| `BRIDGE_HOST` | IP do Tailscale do computador (não use `0.0.0.0`) |
| `BRIDGE_PORT` | `8788` |
| `BRIDGE_API_KEY` | a "chave de acesso do servidor" que você vai digitar no app |
| `HERMES_BASE_URL` / `HERMES_API_KEY` | API local do Hermes |
| `AGENT_NAME` | nome do seu agente (o Gemini usa na conversa) |
| `OWNER_NAME` | como o agente chama você |
| `GEMINI_LIVE_MODEL` / `GEMINI_LIVE_VOICE` / `GEMINI_LIVE_LANGUAGE` | ex.: `gemini-4-live`, `Charon`, `pt-BR` |

> **Pegadinha:** o `.env` é carregado pelo shell. Valor com espaço precisa de aspas,
> senão o serviço não sobe.

O `scripts/run_live.sh` lê a `GEMINI_API_KEY` do `~/.hermes/.env` e roda com o Python do
Hermes (`~/.hermes/hermes-agent/venv`), que já tem `google-genai` e `websockets`.
Se o seu Hermes estiver em outro lugar, ajuste esse script.

### 4.4 Subir como serviço (Linux, systemd de usuário)
Para não depender de um terminal aberto. Exemplo do relay de voz:

```ini
# ~/.config/systemd/user/oculos-live.service
[Unit]
Description=Óculos Hermes - Gemini Live
After=network-online.target

[Service]
ExecStart=%h/caminho/do/projeto/scripts/run_live.sh
Restart=on-failure
RestartSec=5
StandardOutput=append:%h/caminho/do/projeto/live.log
StandardError=append:%h/caminho/do/projeto/live.log

[Install]
WantedBy=default.target
```

Faça um igual para a ponte (`scripts/run_bridge.sh`, porta 8788) e ligue os dois:

```sh
systemctl --user daemon-reload
systemctl --user enable --now oculos-live oculos-ponte
loginctl enable-linger $USER     # mantém os serviços depois do logout
ss -ltnp | grep -E '8788|8791'   # os dois precisam aparecer
```

No Mac, use o `scripts/install_service.sh` (launchd).

---

## 5. Passo 3: compilar e instalar o app

```sh
cd android
./gradlew assembleDebug          # sem internet: ./gradlew --offline assembleDebug
# APK em app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- **ADB sem fio:** só funciona com o celular no **Wi-Fi** (no 4G/5G a depuração desliga), e a porta
  muda a cada vez que você religa a "Depuração sem fio". Se não achar, use `adb devices` e o nome
  `adb-<serial>._adb-tls-connect._tcp`.
- O APK passa de 30 MB. Se for mandar por um app de mensagem com limite, sirva pelo Tailscale
  (`python3 -m http.server --bind 100.x.y.z`).
- Instalar por cima fecha o app. Abra de novo e reconecte.

---

## 6. Passo 4: configurar o app

1. Abra o app e toque na **engrenagem** (Configurações).
2. **Seu primeiro nome:** aparece na saudação do topo.
3. **Endereço do computador (servidor Hermes):** `http://100.x.y.z:8788` (IP do Tailscale + porta da ponte).
   O Tailscale do celular precisa estar ligado.
4. **Chave de acesso do servidor:** a `BRIDGE_API_KEY` do `.env`. Não é a senha da Meta nem do Tailscale.
   O app guarda a chave criptografada (Android Keystore).
5. **Idioma da conversa** e **Salvar e fechar**.
6. Toque em **Testar servidor**. Depois **Conectar óculos** e aceite o que o Meta AI pedir
   (registro e microfone).
7. Toque em **Iniciar escuta nos óculos** e fale.

O relay de voz usa o mesmo IP com a porta **8791** (fixa no app). Não precisa configurar.

---

## 7. Como usar no dia a dia

### Gestos (com o app aberto ou em segundo plano e os óculos conectados)
| Gesto | O que faz |
|--|--|
| **2 cliques no botão de captura** (o botão de cima da haste) | abre a conversa com o seu agente |
| **1 clique** no botão de captura | tira foto (salva em `Pictures/HermesGlasses`) |
| **Segurar** o botão de captura | começa/para a gravação de vídeo (`Movies/HermesGlasses`, até 5 min, sem som nesta versão) |
| Toque simples na haste | é do próprio óculos (play/pause). **Não chega ao app.** |

### Tela do app
- **Óculos** e **Escuta persistente** são interruptores. LED menta = ligado, violeta = conectando, apagado = desligado.
- **Escuta persistente** deixa os óculos ouvindo a palavra de ativação ("Oi, Hermes") sem tocar em nada.
  Gasta bateria (o Bluetooth fica aberto como numa ligação), então desliga sozinha após 10 min sem uso.
- O **anel do mostrador** controla o volume de chamada, que é o volume dos óculos.
- **Voltar** só esconde o app. Para desligar tudo, arraste o app para fora da lista de recentes.
- A conversa ao vivo encerra sozinha depois de 20 s sem ninguém falar, ou após 10 min.
- Enquanto o agente fala, você não consegue interromper com a voz (o app manda silêncio para não
  gerar eco). Para cortar, use o botão de captura.

---

## 8. Descobertas e solução de problemas

Organizado por sintoma. Em cada um: a causa que encontramos e o que resolveu.

### Conexão com os óculos
| Sintoma | Causa | O que fazer |
|--|--|--|
| Meta AI diz "Não é possível conectar este app aos seus óculos" | Modo Desenvolvedor desligado | refaça o passo 3.4 |
| "O modo de desenvolvedor precisa de uma conta verificada" | regra nova da Meta | passos 3.1 a 3.3 |
| `START_ERROR_DEVICE_UNAVAILABLE` | óculos no estojo (lá eles ficam desligados) | tire do estojo e coloque no rosto |
| `START_ERROR_DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED` (o som de ativar e desativar toca quase junto) | a parte DAT dos óculos não está instalada. Acontece também depois de resetar os óculos | **desligue** o Modo Desenvolvedor, espere uns 10 s, **religue** e toque em **Instalar**. Reiniciar os óculos e atualizar o Meta AI **não** resolvem |
| App Meta AI mostra atualização pendente dos óculos | firmware antigo | atualize antes de mexer no Modo Desenvolvedor (Wi-Fi, óculos perto e carregando) |

### Microfone (os óculos não te ouvem)
| Sintoma | Causa | O que fazer |
|--|--|--|
| Som de ativação toca, você fala e nada acontece. O Meta AI também ficou surdo | configuração de microfone dos óculos | Meta AI → Dispositivos → seus óculos → Ajuda e suporte → ligar **"Solução de problemas do microfone"**. Se não bastar, ligue também **"Ajuste do microfone"**. Foi isto que resolveu para nós |
| Meta AI não capta voz depois de reset ou atualização | o Meta AI perdeu a permissão de microfone | `adb shell pm grant com.facebook.stella android.permission.RECORD_AUDIO` e `adb shell appops set com.facebook.stella RECORD_AUDIO allow`. Depois religue o Bluetooth do celular |
| No `live.log`, "volume máximo" fica baixo (abaixo de ~220) ou cravado num valor fixo | o canal só entrega silêncio ou ruído | **não** aplique ganho no servidor: só amplifica ruído (testamos). O problema está antes, nos itens acima |
| "Hey Meta" mudo enquanto o app está ouvindo | os dois disputam o microfone | normal. Desligue a escuta do app e o Hey Meta volta em uns 15 s |

Teste que separa as causas: grave um vídeo com os próprios óculos. Vídeo com som bom e conversa
muda = o microfone está bom, o problema é o canal de voz do Bluetooth (configuração acima).

### Gatilhos e gestos
- **A haste não serve de gatilho.** O toque simples é do firmware (pausa a câmera, play/pause de
  mídia) e nunca chega ao app. O toque duplo chegou uma vez em várias tentativas. Não confie nele.
- **O botão de captura só chega ao app se o app pedir.** A lista de fontes em `InputsConfiguration`
  precisa ter `InputSource.CAPTURE_BUTTON`. Sem isso o botão parece "morto" e dá vontade de culpar o firmware.
- **Quando o app assina o botão, a foto nativa deixa de funcionar** (o app consome o clique).
  Por isso o próprio app tira a foto e grava o vídeo.
- **O SDK entrega o clique simples ANTES do duplo.** Por isso a foto espera ~700 ms; se vier o segundo
  clique, a foto é cancelada e abre a conversa. Sem essa espera, todo duplo vira foto.
- Os eventos só chegam com a sessão DAT `started`. Sessão `paused` = nada chega.

### Voz e nome do agente
- **A palavra de ativação precisa ser algo que o reconhecedor dos óculos entenda.** "Oi, Hermes" funciona
  (o app aceita variações como "ermes", "lermes", "germes"). Vários nomes próprios são ouvidos como outra
  coisa (um dos que testamos virou "olhou pra mim"). Teste o seu antes de adotar.
- **Chamar o agente pelo nome no meio da conversa** se resolve no prompt do Gemini (`_system()` no
  `live_relay.py`), não no app: quem ouve ali é o Gemini. Ponha a regra no topo do prompt.
- O Gemini às vezes responde sozinho em vez de chamar o agente. Deixe claro no prompt que perguntas
  sobre você, sua agenda, contas e tarefas vão **sempre** para o `ask_agent`.
- **Fala picotada quando o agente usa uma ferramenta:** se o relay esperar (`await`) a ferramenta dentro do
  laço que recebe o áudio do Gemini, o áudio para de ser repassado. Rode as chamadas em
  `asyncio.create_task` e devolva a resposta ao terminar.
- Velocidade da voz: o app toca a voz do Gemini a 1,3x com o mesmo tom
  (`SPEED` em `audio/LiveVoiceSession.kt`).
- O sinal de ativação some se tocar com o microfone aberto (os óculos calam o som do celular nessa hora).
  O app pausa o microfone, toca o sinal e reabre em 1,5 s.

### Celular e segundo plano
- Com a sessão aberta, a conversa continua com o app em segundo plano e a tela apagada.
  Para o Android não matar o app, por ADB:
  ```sh
  adb shell dumpsys deviceidle whitelist +ai.hermes.glasses
  adb shell appops set ai.hermes.glasses RUN_ANY_IN_BACKGROUND allow
  adb shell am set-standby-bucket ai.hermes.glasses active
  ```
- Abrir uma conversa nova com o app **fechado** ainda não funciona. Deixe o app aberto ou em segundo plano.
- Se o serviço do app cair logo ao ligar, faltam permissões: Bluetooth (conectar e procurar),
  microfone e notificações.

### Servidor
- "Plain HTTP is allowed only for a Tailscale or local address": use o IP do Tailscale.
- O celular não alcança o computador: `tailscale status` precisa listar o celular, e o `BRIDGE_HOST`
  tem que ser o IP do Tailscale, não `127.0.0.1`.
- A ponte rodando num terminal some quando o computador reinicia. Use o serviço do passo 4.4.

---

## 9. Comandos de diagnóstico

```sh
# O que o app está fazendo (tag HermesWake)
adb logcat -d -v time --pid=$(adb shell pidof ai.hermes.glasses) | grep HermesWake
# Só os eventos de gesto
adb logcat -d | grep HermesWake | grep -E "DIAG|tap|trigger|capture button"

# Voz no servidor: entrada (volume), chamadas ao agente e respostas
tail -f live.log
grep -E "uplink|agent|turn:" live.log

# Quem está gravando, e de qual fonte (VOICE_COMMUNICATION = canal de voz dos óculos)
adb shell dumpsys audio | grep -E "rec (update|stop)"
adb shell dumpsys audio | grep updateCommunicationRoute

# Volume de chamada (o dos óculos), faixa 1 a 15
adb shell cmd media_session volume --stream 0 --get

# Soltar os óculos para testar o Meta AI sozinho
adb shell am force-stop ai.hermes.glasses
```

Dicas de ADB que nos pouparam dor de cabeça:
- Feche a cortina de notificações antes de tocar na tela por ADB: `adb shell cmd statusbar collapse`.
  Um arrasto que começa perto do topo abre a cortina.
- Antes de cada toque ou texto por ADB, confira se o app certo está na frente:
  `adb shell dumpsys window | grep mCurrentFocus`. Se a pessoa estiver usando o celular, o toque vai
  parar em outro app.
- Abas anônimas do Chrome saem pretas no print da tela. Confira o resultado pelo texto da página.
- Para conhecer o SDK sem documentação: extraia o `.aar` de `~/.gradle/caches/.../com.meta.wearable/`
  e rode `javap -public` nas classes.

### Testar a tela sem atrapalhar ninguém: emulador
Útil para mexer no visual enquanto o celular está em uso:

```sh
sdkmanager "emulator" "system-images;android-35;google_apis;x86_64"
avdmanager create avd -n hermes_test -k "system-images;android-35;google_apis;x86_64" -d pixel_7
emulator -avd hermes_test -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot -port 5560 &
adb -s emulator-5560 wait-for-device
adb -s emulator-5560 shell getprop sys.boot_completed     # espere dar 1
adb -s emulator-5560 install -r app-debug.apk
for p in BLUETOOTH_CONNECT BLUETOOTH_SCAN RECORD_AUDIO POST_NOTIFICATIONS; do
  adb -s emulator-5560 shell pm grant ai.hermes.glasses android.permission.$p
done
adb -s emulator-5560 exec-out screencap -p > tela.png
adb -s emulator-5560 emu kill
```

O emulador não tem óculos nem vibração. Serve para layout, painéis e textos.

---

## 10. Personalizar

- **Nome do agente e o seu:** `AGENT_NAME` e `OWNER_NAME` no `.env`. Nada pessoal vai no código.
- **Voz:** `GEMINI_LIVE_VOICE` (ex.: `Charon`) e `GEMINI_LIVE_LANGUAGE`.
- **Visual:** a tela é montada em código em `MainActivity.kt` (sem XML). Estilo neumórfico escuro:
  fundo `#1C202B`, cartões `#212532→#1A1D28`, poço `#121524`, violeta `#9673F1`/`#C4AFFE`,
  menta `#63F3D8`, texto `#E9ECF3`. O relevo é desenhado pela classe `NeuDrawable`.
  Regra que adotamos: **tela única, sem rolagem**. O mostrador ocupa o espaço que sobra.
- **Botões com peso:** ao tocar, o botão afunda (escala 0,96 com volta em mola) e vibra 14 ms.
- **Ícone:** `tools/make_icon_v3.py` monta o ícone adaptativo a partir de uma arte quadrada
  (`tools/icon-art/`). Para trocar, gere sua arte e rode:
  `python3 tools/make_icon_v3.py sua-arte.png android/app/src/main/res /tmp/previa`.
  O Android só mostra os 72 dp do centro do ícone, então deixe uma margem na arte.

---

## 11. Limitações conhecidas

- Abrir conversa com o app totalmente fechado ainda não funciona.
- A transcrição da Meta nos óculos (Speech) é experimental e pode ser liberada só para algumas contas.
  Por isso a conversa passou para o Gemini Live.
- Tudo depende do computador ligado.
- Vídeo gravado pelo app ainda não tem som.
- Nada de pagar, enviar mensagem a terceiros ou publicar pelos óculos sem confirmação.
  Recomendamos manter essa regra no seu agente.
