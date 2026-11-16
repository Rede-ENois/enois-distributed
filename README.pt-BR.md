# É Nóis Distributed

[English](README.md) | Português (Brasil)

O É Nóis Distributed é um projeto para permitir que o Énóis cresça com recursos
computacionais compartilhados por pessoas e organizações expressamente
autorizadas. Uma pessoa poderia contribuir com uma VPS ou um servidor físico.
O próprio Énóis poderia adicionar máquinas da sua infraestrutura quando a demanda
aumentasse. Juntas, essas máquinas ampliariam a capacidade da plataforma e
ajudariam na recuperação de falhas.

O objetivo é uma rede cooperativa em que cada participante tenha um papel claro
e permissões limitadas. Contribuir com um servidor deve ajudar a sustentar a
plataforma, enquanto dados sensíveis e decisões administrativas permanecem sob
controle da infraestrutura confiável.

Este repositório constrói essa infraestrutura em **Kof na JVM**, começando pela
comunicação e pelo gerenciamento dos workers necessários para conectar essas
máquinas. A [visão original](docs/ideation/distributed_system.md) explica a
proposta mais ampla.

## O que queremos construir

A rede deverá distribuir requisições da aplicação, tarefas em segundo plano,
entrega de conteúdo e outras cargas autorizadas conforme a capacidade disponível.
Máquinas locais deverão ajudar a absorver picos de tráfego, e nós em outras
localidades deverão reduzir a dependência de um único servidor, provedor ou região.

Alguns princípios orientam esse trabalho:

- **Participar exige aprovação.** Cada nó precisa de autorização explícita e de
  um escopo de atuação definido. Oferecer capacidade computacional não concede
  autoridade administrativa.
- **Os dados permanecem sob controle confiável.** O banco da aplicação continua
  sendo a fonte oficial, e os workers devem usar APIs com permissões específicas,
  em vez de receber credenciais do banco.
- **As falhas precisam de limites.** Um nó desconectado ou comprometido não deve
  derrubar o restante da rede nem ganhar privilégios adicionais.
- **A recuperação precisa ser observável e testada.** Relatórios de saúde,
  reconciliação, visibilidade operacional e testes de falha fazem parte do projeto.

Esses são objetivos para a evolução da plataforma. A implementação atual cobre
a primeira parte: aprovar workers e acompanhar sua conexão com o plano de controle.

## O que funciona hoje

A base de comunicação (**M0**) e o marco de participação dos workers (**M1**)
estão implementados. Já é possível iniciar um plano de controle, aprovar o ID de
um worker, emitir seu token e acompanhar a entrada, os relatórios de saúde,
a desconexão e a reconexão do agente. Também é possível criar um cluster de
CP/etcd e adicionar nós de CP com aprovação por token; consulte o
[guia de clusters](docs/clusters.md).

No modo gerenciado, `init` gera e salva o token administrativo compartilhado dos
CPs. `init` e `join` baixam e verificam o etcd automaticamente em Linux AMD64/ARM64;
use `ETCD_BIN` para uma instalação v3.6 existente. A preparação usa GNU tar e acesso
HTTPS aos servidores de download. Por padrão, `init`/`join` exigem root e systemd,
instalam um serviço em segundo plano e habilitam o CP e seu etcd supervisionado
na inicialização do sistema. O [guia de serviços](docs/services.md) explica a
operação e o modo explícito de diagnóstico em primeiro plano.

| Executável | O que faz |
| --- | --- |
| `enois-cp` | Executa o plano de controle; pode criar, adicionar e reiniciar um nó gerenciado de CP/etcd, ou usar um etcd externo no modo independente. |
| `enois-worker` | Executa o agente que se conecta ao CP, apresenta seu token, envia heartbeats e se reconecta após falhas de rede. |
| `enoisctl` | Permite aprovar workers e nós de CP, consultar os membros do cluster e verificar o estado dos nós e a saúde dos serviços de diagnóstico. |

Os workers iniciam a conexão; não precisam abrir uma porta para receber conexões.
Um worker parado passa para `OFFLINE` após o prazo de heartbeat, que é de cinco
segundos por padrão. Os hashes dos tokens ficam no arquivo do CP independente ou
no etcd compartilhado dos clusters gerenciados. As sessões dos workers permanecem
locais ao CP conectado; agentes aprovados com tokens válidos podem se reconectar
a esse CP após sua reinicialização.

Esta é uma **implementação de desenvolvimento para redes confiáveis**. Clusters
gerenciados coordenam a entrada de CPs pelo etcd, enquanto o controle global das
sessões e a troca automática de CP pelos workers ainda estão no plano. Os serviços
usam transporte sem criptografia, e a inspeção de workers é aberta a essa rede.
Implantação de aplicações, roteamento de requisições, certificados dos nós e
revogação imediata também permanecem como próximos passos. Um worker `ONLINE`
indica contato com seu agente; isso não significa que um backend da aplicação
esteja em execução.

## Experimente localmente

Para usar aplicações prontas com seu próprio Java, consulte o
[guia de releases executáveis](docs/releases.md). Atualizações na `main` publicam
arquivos versionados para Linux x86_64 com `enois-cp`, `enois-worker` e `enoisctl`.

Você precisa de Linux, Bash, da distribuição oficial **Kof 0.7.0 para JVM**, de
**Maven 3.9+** e de **JDK 21+** para compilar o código. As aplicações compiladas
incluem seu próprio Java. A suíte de testes exige OpenSSL, ripgrep (`rg`) e as ferramentas de análise do systemd.

O passo a passo abaixo usa o modo independente. Para criar o banco do etcd junto
com o primeiro CP e adicionar outros nós de CP/etcd, siga o [guia de clusters](docs/clusters.md).

Execute os comandos a partir da raiz do repositório. Este passo a passo usa o modo
independente em primeiro plano; mantenha o CP e o worker em terminais separados.

### 1. Compile as aplicações

```sh
./scripts/build.sh
```

Se as ferramentas estiverem fora do `PATH`, defina `KOF` e `MVN` com os caminhos
dos executáveis. `KOF_ROOT` localiza o Kof durante a compilação. A execução usa a
distribuição em `target/enois/` e nunca compila automaticamente.
O [guia de compilação](docs/control-plane.md#build) traz os detalhes.

### 2. Inicie o plano de controle

Escolha um segredo administrativo com pelo menos 32 caracteres e mantenha-o na
máquina do CP ou de administração. Substitua o valor de exemplo abaixo:

```sh
export CP_ADMIN_TOKEN='<segredo-administrativo-com-pelo-menos-32-caracteres>'
./scripts/enois-cp
```

A porta pública padrão é `50051`. É possível experimentar a participação de
workers sem executar o etcd: o CP registrará falhas nas consultas ao etcd, mas
a aprovação e os heartbeats continuarão funcionando. O comando `enoisctl health`
mede essas verificações do etcd e indicará falha até que elas tenham sucesso.
Para executá-las também, siga o [guia de configuração do etcd](docs/control-plane.md#start-etcd-and-the-control-plane).

### 3. Aprove o worker antes de iniciá-lo

Em um terminal de administração, configure o **mesmo** segredo administrativo
usado pelo CP e cadastre o ID do worker:

```sh
export CP_ADMIN_TOKEN='<mesmo-segredo-administrativo-usado-no-cp>'
./scripts/enoisctl register worker-01
```

O CP retorna um token de worker. Guarde esse valor para o próximo passo.
A aprovação, por si só, não faz o worker aparecer como Online.

### 4. Inicie o worker com seu token

Em um terminal do worker, substitua o token de exemplo pelo valor recebido:

```sh
CP_ENDPOINT=http://127.0.0.1:50051 \
  WORKER_NODE_ID=worker-01 WORKER_TOKEN='<token-de-worker-emitido-pelo-cp>' \
  ./scripts/enois-worker
```

Para usar outra máquina, compile o projeto nela também e substitua `127.0.0.1`
pelo endereço acessível do CP. Cada worker precisa de seu próprio ID e token.
O worker precisa de `WORKER_TOKEN`; mantenha `CP_ADMIN_TOKEN` na máquina de
administração.

Os tokens são vinculados ao ID do worker e expiram após 24 horas por padrão.
Emitir outro token substitui o anterior para novos registros. A expiração ou
substituição não encerra uma sessão já ativa. O [guia dos workers](docs/workers.md)
explica o armazenamento dos tokens, a configuração, as reconexões e os limites
atuais de segurança.

### 5. Consulte o worker

De volta ao terminal de administração:

```sh
./scripts/enoisctl nodes
./scripts/enoisctl node worker-01
```

Pare o worker, espere cerca de cinco segundos e consulte-o novamente para ver
`OFFLINE`. Reinicie-o com seu token válido para acompanhar sua reconexão.
Preserve o arquivo de aprovação do CP, por padrão
`var/enois-cp/workers.properties`, entre reinicializações do CP.

## Os próximos passos

| Marco | Resultado | Estado |
| --- | --- | --- |
| M0 — Base de comunicação | Cliente, servidor, balanceamento gRPC e conexão com o etcd. | Implementado |
| M1 — Workers podem participar | Aprovação administrativa, registro com token, relatórios de saúde e reconexões. | Implementado |
| M2 — Uma aplicação funciona de ponta a ponta | Dois workers atendem um backend por meio de um gateway e de uma API confiável de acesso a dados. | Planejado |
| M3 — A plataforma se recupera | Roteamento conforme a prontidão, estado desejado persistente, reconciliação e recuperação de réplicas. | Planejado |
| M4 — Colaboradores externos autorizados | Identidade dos nós, autorização, revogação, isolamento, alta disponibilidade e visibilidade operacional. | Planejado |

A criação de clusters de CP/etcd já está disponível como base para os marcos de
recuperação e alta disponibilidade. Isso ainda não entrega a troca automática de
CP pelos workers nem a alta disponibilidade dos gateways.

O [plano de implementação](docs/planning/plan.md) define os critérios de aceitação
de cada marco. O [backlog](docs/planning/backlog.md) acompanha o trabalho necessário
para entregá-los.

## Trabalhando no projeto

Os pontos de entrada dos executáveis ficam em `apps/enois-cp`, `apps/enois-worker`
e `apps/enoisctl`. O código Kof compartilhado fica em `src`: o módulo gRPC em
`engine/grpc`, o gerenciamento dos nós em `internal/control/registry` e o agente em
`internal/worker`. A validação de IDs e textos compartilhada pelo CP e pelo worker
fica em `internal/control/NodeValidation.kf`. O ciclo de vida dos nós gerenciados e
as regras de entrada no cluster ficam em `internal/control/coordinator`.
Pequenos componentes Java em
`src/interop` cuidam da interoperabilidade, dos codecs protobuf e do armazenamento
das credenciais. Os contratos de comunicação ficam em `proto`, e os testes, em
`tests`.

Execute a suíte completa com:

```sh
./scripts/test.sh
```

Ela cobre interoperabilidade gRPC e TLS, aprovação e rejeição de credenciais,
expiração de sessões, partições de rede, reconexões, reinicialização do CP e
consultas ao etcd. A suíte atual tem 43 testes. Para uma verificação com processos
separados usando um etcd real, instale etcd v3.6 e Python 3, compile e execute:

```sh
ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-etcd.sh
# Três nós de CP/etcd, entradas interrompidas, respostas perdidas e falha de membro:
ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-cluster.sh
```

Consulte [AGENTS.md](AGENTS.md) para conhecer as convenções de Kof e as restrições
do compilador usadas aqui. Ao contribuir, mantenha a implementação, seus testes
e as duas versões do README em sincronia, seguindo o escopo do plano de marcos.

## Saiba mais

| Documento | Consulte para… |
| --- | --- |
| [Visão original](docs/ideation/distributed_system.md) · Português | Entender a rede cooperativa, os princípios de confiança e os objetivos de longo prazo. |
| [Desenho do sistema](docs/system/system_design.md) | Entender os limites entre componentes, as sessões, a aprovação, o controle dos dados e a coordenação. |
| [Guia de clusters](docs/clusters.md) | Criar o cluster, aprovar nós de CP, retomar entradas e reiniciar o etcd gerenciado. |
| [Serviços do sistema](docs/services.md) | Instalar a supervisão de CP/etcd como root, habilitar o início automático, consultar logs e atualizar. |
| [Releases executáveis](docs/releases.md) | Baixar e executar aplicações, gerar pacotes e entender as versões automáticas. |
| [Guia do plano de controle](docs/control-plane.md) | Configurar o CP, preparar o etcd e usar a API de diagnóstico. |
| [Guia dos workers](docs/workers.md) | Aprovar um worker, emitir seu token, executar o agente e investigar reconexões. |
| [Módulo gRPC](docs/engine/README.md) | Trabalhar com as APIs de transporte, credenciais, balanceamento e limites de interoperabilidade. |
| [Plano de implementação](docs/planning/plan.md) | Acompanhar os marcos de entrega e seus critérios de sucesso. |
| [Backlog](docs/planning/backlog.md) | Encontrar as próximas tarefas de implementação. |
