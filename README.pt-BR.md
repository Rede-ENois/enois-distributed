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
a entrada dos workers e um caminho completo de aplicação: dois workers podem
servir o mesmo backend por um gateway e um serviço de dados confiável.

## O que funciona hoje

A base de comunicação (**M0**) e o marco de participação dos workers (**M1**)
estão implementados, junto com **M2** e **M3**: recuperação de réplicas confiáveis e tarefas delegadas limitadas.
Já é possível iniciar um plano de controle, aprovar o ID de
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
| `enoisctl` | Aprova nós, consulta a participação e cria, consulta ou remove atribuições de aplicações. |
| `enois-gateway` | Expõe APIs HTTP e encaminha requisições por túneis iniciados pelos workers prontos. |
| `enois-data` | Mantém APIs autenticadas de registros e tarefas, armazenamento durável e publicação validada de mídia. |
| `enois-example-data` | Preserva o exemplo legado de chave/valor do M2. |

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
A implantação e o roteamento usam um controlador com lease e credenciais
temporárias. O estado desejado sobrevive à reinicialização do CP; certificados,
alta disponibilidade completa e revogação imediata permanecem como próximos passos. Um worker `ONLINE`
indica contato com seu agente; isso não significa que um backend da aplicação
esteja em execução.

## Experimente localmente

Para usar aplicações prontas com seu próprio Java, consulte o
[guia de releases executáveis](docs/releases.md). Atualizações na `main` publicam
arquivos versionados para Linux x86_64 com os seis executáveis e seu próprio Java.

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

## Execute réplicas confiáveis e workers auxiliares

O [guia de aplicações](docs/applications.md) inicia `enois-gateway`, `enois-data`
e um CP conectado ao etcd. Conceda os papéis separadamente do cadastro dos nós,
depois implante duas réplicas usando um conjunto com capacidade reserva:

```sh
./scripts/enoisctl deploy demo 1.0.0 replica-a,replica-b,replica-c 2 data-01
./scripts/enoisctl deployments
curl http://127.0.0.1:8080/apps/demo/version
```

Uma réplica perdida é substituída por uma reserva compatível. Papéis, descoberta
e estado desejado sobrevivem à reinicialização do CP. Credenciais assinadas
permitem atender sem consultar o CP a cada requisição, até o prazo limitado de
expiração durante uma interrupção.

Workers auxiliares confiáveis buscam tarefas versionadas de texto/mídia diretamente
no serviço de dados. Alteração do registro e intenção de tarefa são confirmadas
juntas; leases de tentativa, validação e deduplicação protegem a publicação.
O serviço também oferece uma rota HTTP autenticada com intervalos de bytes para
mídia. Réplicas e workers não recebem credenciais nem acesso direto ao banco.

Os exemplos são genéricos. O próximo passo é integrar o backend Java e o frontend
reais, adaptando a persistência às APIs do plano de dados. Execução externa pela
comunidade depende dos controles de identidade, isolamento e autorização do M4.
Gateway e adaptador de dados ainda têm um único proprietário; o ambiente continua
voltado ao desenvolvimento em infraestrutura confiável.

O serviço de dados faz parte do plano de dados confiável e executa em um nó
próprio, `enois-data`. O M4 incluirá registro autenticado desses nós no CP e vários
nós de dados com uma única autoridade de escrita por grupo de banco de dados.
No M3, o CP registra o endpoint aprovado; o processo de dados ainda não faz sua
própria entrada nem envia heartbeats ao CP. Veja o
[modelo dos nós de dados](docs/system/data_plane.md#dedicated-data-nodes-and-database-authority-m4).

## Os próximos passos

| Marco | Resultado | Estado |
| --- | --- | --- |
| M0 — Base de comunicação | Cliente, servidor, balanceamento gRPC e conexão com o etcd. | Implementado |
| M1 — Workers podem participar | Aprovação administrativa, registro com token, relatórios de saúde e reconexões. | Implementado |
| M2 — Aplicação de ponta a ponta | Dois workers atendem um backend genérico versionado por um gateway e uma API de dados persistente compartilhada. | Implementado |
| M3 — Recuperação e execução delegada | Papéis e alocação persistentes, recuperação de réplicas e delegação limitada de mídia/tarefas. | Implementado com exemplos genéricos |
| Integração Java — entre M3 e M4 | Validar o frontend real, réplicas Java confiáveis, posts/mídia e uma operação delegada. | Planejado |
| M4 — Colaboradores externos autorizados | Identidade, grupos de nós de dados registrados com uma autoridade de banco protegida contra escritores antigos, autorização, isolamento, alta disponibilidade e operação. | Planejado |

A criação de clusters de CP/etcd já está disponível como base para os marcos de
recuperação e alta disponibilidade. Isso ainda não entrega a troca automática de
CP pelos workers nem a alta disponibilidade dos gateways.

O [plano de implementação](docs/planning/plan.md) define os critérios de aceitação
de cada marco. O [backlog](docs/planning/backlog.md) acompanha o trabalho necessário
para entregá-los.

## Trabalhando no projeto

Os pontos de entrada dos executáveis ficam em `apps/enois-cp`, `apps/enois-worker`,
`apps/enoisctl`, `apps/enois-gateway`, `apps/enois-data` e `apps/enois-example-data`.
O código Kof compartilhado fica em `src`: o módulo gRPC em
`engine/grpc`, o gerenciamento dos nós em `internal/control/registry` e o agente em
`internal/worker`. A validação de IDs e textos compartilhada pelo CP e pelo worker
fica em `internal/control/NodeValidation.kf`. O ciclo de vida dos nós gerenciados e
as regras de entrada no cluster ficam em `internal/control/coordinator`.
Componentes Java em `src/interop` cuidam da interoperabilidade, dos codecs
protobuf, das credenciais, do HTTP e dos exemplos de backend e armazenamento.
As atribuições ficam em `internal/application`. O roteamento, as sessões, as filas
e o ciclo de vida do gateway são Kof em `internal/gateway`; seus adaptadores Java
ficam em `src/interop/internal/gateway`. O [guia do gateway](docs/gateway.md) acompanha
uma requisição do frontend até o backend local do worker. Os contratos ficam em `proto`, e os testes,
em `tests`.

Execute a suíte completa com:

```sh
./scripts/test.sh
```

Ela cobre interoperabilidade gRPC e TLS, aprovação e rejeição de credenciais,
expiração de sessões, partições de rede, reconexões, reinicialização do CP e
consultas ao etcd. A aceitação do M3 usa etcd real, duas réplicas ativas e uma
reserva, um worker auxiliar, tarefas/mídia duráveis, recuperação e sobrecarga.
Python 3 é necessário. Defina `ETCD_BIN` ou permita que o teste baixe e verifique
a versão fixada do etcd em `target/`. Para testes adicionais usando um etcd real, instale etcd
v3.6, compile e execute:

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
| [Guia do gateway](docs/gateway.md) | Entender o caminho HTTP pelos túneis dos workers e a divisão entre Kof e interop Java. |
| [Guia de aplicações](docs/applications.md) | Implantar em dois workers, acessar o backend e testar dados compartilhados ou um backend HTTP próprio. |
| [Guia dos workers](docs/workers.md) | Aprovar um worker, emitir seu token, executar o agente e investigar reconexões. |
| [Módulo gRPC](docs/engine/README.md) | Trabalhar com as APIs de transporte, credenciais, balanceamento e limites de interoperabilidade. |
| [Plano de implementação](docs/planning/plan.md) | Acompanhar os marcos de entrega e seus critérios de sucesso. |
| [Backlog](docs/planning/backlog.md) | Encontrar as próximas tarefas de implementação. |
