> Visão original de longo prazo. Este documento não representa funcionalidades
> já implementadas. O [plano de implementação](../planning/plan.md) define os marcos e o
> [desenho do sistema](../system/system_design.md) registra as decisões atuais.


Arquitetura descentralizada, cooperativa e resiliente de processamento e infraestrutura

1. Visão e objetivo

Quero projetar e implementar uma arquitetura de infraestrutura distribuída para o Énóis, transformando a plataforma em uma rede cooperativa capaz de utilizar recursos computacionais disponibilizados por pessoas e organizações expressamente autorizadas.

O objetivo é permitir que terceiros disponibilizem servidores, VPS, máquinas físicas ou infraestrutura própria para executar instâncias auxiliares do Énóis, contribuindo com processamento, capacidade de atendimento, distribuição de conteúdo e resiliência operacional.

A arquitetura precisa permitir que:

- Uma pessoa autorizada possa subir um nó em sua própria VPS.
- Uma organização possa disponibilizar infraestrutura para a rede.
- O próprio Énóis possa adicionar nós dentro de sua infraestrutura local.
- Nós possam ser adicionados e removidos dinamicamente.
- O processamento seja distribuído inteligentemente conforme a capacidade disponível.
- A plataforma consiga absorver picos de tráfego sem depender exclusivamente da infraestrutura principal.
- A rede continue operando em situações de degradação ou indisponibilidade parcial.
- Todos os nós sejam administrados, monitorados e auditáveis.

A visão é construir uma rede de infraestrutura compartilhada, na qual cada participante contribui com recursos computacionais e recebe uma autorização rigorosamente delimitada sobre o que pode executar.

Não quero simplesmente replicar o backend em várias VPS. Quero uma arquitetura distribuída de verdade.

2. Princípios arquiteturais

A implementação deve respeitar os seguintes princípios:

1. Zero Trust: nenhum nó é confiável simplesmente porque pertence à rede.
2. Least Privilege: cada nó recebe exclusivamente as permissões necessárias para suas funções.
3. Fail Secure: falhas de autenticação, comunicação ou validação não devem conceder privilégios adicionais.
4. Stateless Whenever Possible: priorizar serviços sem estado local para facilitar distribuição e substituição de nós.
5. Horizontal Scalability: permitir adicionar capacidade sem reestruturar toda a plataforma.
6. Fault Isolation: falhas em um nó não podem contaminar os demais.
7. Data Sovereignty: dados pessoais e informações sensíveis permanecem sob controle da infraestrutura autorizada.
8. Graceful Degradation: funcionalidades podem ser reduzidas temporariamente sem derrubar toda a plataforma.
9. Observability: todos os nós precisam oferecer métricas, logs e indicadores operacionais.
10. Human Authorization: nenhum servidor entra na rede automaticamente sem autorização expressa.

11. Arquitetura geral da rede

Projetar uma arquitetura composta por três camadas principais.

3.1. Control Plane

O plano de controle é responsável por administrar a rede.

Deve possuir:

- Registro de nós.
- Autenticação e autorização.
- Gestão de certificados.
- Distribuição de configurações assinadas.
- Gerenciamento de permissões.
- Descoberta de nós disponíveis.
- Monitoramento de saúde.
- Controle de capacidade.
- Distribuição de tarefas.
- Gestão de versões.
- Revogação imediata de nós.
- Histórico de operações.
- Políticas de segurança.

O Control Plane é a autoridade sobre a identidade e as permissões dos participantes.

Um nó auxiliar jamais poderá modificar suas próprias permissões, declarar-se confiável ou promover-se a controlador.

3.2. Data Plane

O plano de dados é responsável por executar as operações distribuídas.

Deve permitir:

- Processamento de requisições.
- Distribuição de conteúdo.
- Cache distribuído.
- Processamento assíncrono.
- Execução de tarefas independentes.
- Processamento de imagens.
- Operações computacionalmente intensivas.
- Serviços auxiliares.
- Atendimento de tráfego compatível com as permissões do nó.

A distribuição precisa considerar capacidade computacional, latência, disponibilidade, localização, carga atual e confiabilidade histórica.

3.3. Node Runtime

Criar um runtime padronizado que qualquer participante autorizado consiga instalar.

Esse runtime será responsável por transformar uma máquina comum em um participante da infraestrutura do Énóis.

Deve funcionar em:

- Linux.
- Docker.
- Docker Compose.
- VPS convencionais.
- Servidores físicos.
- Máquinas locais.
- Ambientes de nuvem.

Priorizar uma instalação simples, reproduzível e automatizada.

Idealmente, disponibilizar um comando de instalação e um processo de onboarding com token de autorização de uso único.

4. Tipos de nós

A arquitetura deverá suportar diferentes perfis de participação.

NODE_EDGE

Responsável por distribuição de tráfego, cache, entrega de conteúdo e operações de borda.

NODE_WORKER

Executa tarefas assíncronas e operações computacionalmente intensivas.

NODE_MEDIA

Responsável por processamento, otimização, conversão e distribuição de arquivos de mídia.

NODE_READ_REPLICA

Disponibiliza réplicas de leitura dos dados estritamente autorizados, com sincronização controlada.

NODE_API

Executa instâncias auxiliares dos serviços de API, atendendo requisições que possam ser processadas com segurança fora da infraestrutura principal.

NODE_LOCAL

Executado dentro da própria infraestrutura do Énóis, podendo assumir funções auxiliares ou absorver tráfego emergencial.

NODE_EMERGENCY

Nó previamente preparado para assumir funções específicas durante incidentes, indisponibilidade ou sobrecarga.

Um mesmo servidor poderá executar mais de um perfil, desde que sua capacidade e suas permissões permitam.

5. Onboarding e autorização de participantes

Criar um processo de adesão à rede.

Fluxo esperado:

1. Um administrador autorizado gera uma solicitação de ingresso.
2. É emitido um token de provisionamento de uso único, com validade limitada.
3. O participante instala o Node Runtime.
4. O runtime estabelece uma conexão segura com o Control Plane.
5. O servidor gera ou recebe uma identidade criptográfica própria.
6. O Control Plane verifica a autorização.
7. São negociadas as permissões e os perfis de execução.
8. O nó recebe sua configuração assinada.
9. Executa testes de conectividade e saúde.
10. Após aprovação, passa a integrar a rede.

O onboarding precisa permitir aprovação manual ou automática conforme uma política previamente definida.

Nenhum token de provisionamento poderá ser reutilizado.

A identidade do nó deverá ser independente da máquina, com possibilidade de rotação e revogação.

6. Segurança e isolamento

Esta é uma das partes mais importantes do projeto.

Precisamos considerar que um participante pode ter boas intenções e, ainda assim, operar uma máquina comprometida.

Também precisamos considerar participantes maliciosos.

Implementar:

Identidade e comunicação

- mTLS entre os nós e os serviços de coordenação.
- Certificados individuais por nó.
- Rotação automática de certificados.
- Revogação imediata.
- Autenticação de serviços.
- Assinatura criptográfica das configurações distribuídas.
- Proteção contra replay attacks.
- Nonces, timestamps e identificadores de requisição quando aplicável.

Isolamento

- Execução em containers isolados.
- Usuários sem privilégios administrativos.
- Filesystems restritos.
- Limites de CPU, memória, disco e rede.
- Seccomp e namespaces no Linux.
- AppArmor ou SELinux quando disponíveis.
- Nenhum acesso irrestrito ao Docker socket.
- Nenhum acesso ao host desnecessário.
- Separação de credenciais por serviço.
- Segregação de ambientes.

Proteção de dados

- Nunca distribuir credenciais do banco principal.
- Nunca disponibilizar acesso administrativo ao banco para nós externos.
- Minimizar dados pessoais replicados.
- Criptografar dados em trânsito e em repouso.
- Não distribuir tokens de usuários indiscriminadamente.
- Aplicar políticas de retenção e expiração.
- Garantir conformidade com a LGPD.

Proteção contra nós maliciosos

- Rate limiting individual.
- Limites de requisições.
- Detecção de comportamento anormal.
- Verificação de integridade.
- Monitoramento de alterações inesperadas.
- Isolamento automático em caso de suspeita.
- Revogação e quarentena.
- Auditoria de todas as operações administrativas.

IMPORTANTE: a execução de código fornecido por usuários, HTML, CSS, KofScript ou qualquer conteúdo não confiável nunca deve ocorrer diretamente no ambiente de um nó. Esses recursos precisam continuar isolados em seus próprios sandboxes, independentemente da distribuição da infraestrutura.

7. Distribuição inteligente de processamento

Criar um mecanismo de escalonamento distribuído.

O sistema deverá avaliar continuamente:

- CPU disponível.
- Memória disponível.
- Quantidade de tarefas pendentes.
- Latência de comunicação.
- Tempo médio de processamento.
- Disponibilidade.
- Taxa de falhas.
- Capacidade declarada.
- Capacidade efetivamente observada.
- Localização e restrições de dados.

O scheduler deverá selecionar os nós mais adequados para cada operação.

Não distribuir tarefas indiscriminadamente.

Uma tarefa que exige proximidade com dados sensíveis deve permanecer na infraestrutura autorizada.

Uma tarefa independente de processamento de imagem pode ser enviada para um NODE_MEDIA externo.

Uma operação de cache pode utilizar um NODE_EDGE.

Uma tarefa de processamento assíncrono pode ser distribuída entre vários NODE_WORKER.

Implementar:

- Filas distribuídas.
- Identificadores únicos de tarefas.
- Idempotência.
- Retry com backoff exponencial e jitter.
- Dead Letter Queue.
- Limites de concorrência.
- Priorização de tarefas.
- Cancelamento.
- Timeout.
- Detecção de tarefas abandonadas.
- Controle de sobrecarga.

Garantir que uma mesma tarefa não seja executada de maneira duplicada quando isso puder produzir efeitos colaterais.

Não assumir entrega exatamente uma vez como garantia de infraestrutura. Utilizar mecanismos de idempotência e deduplicação.

8. Distribuição de tráfego e escalabilidade

Permitir que a infraestrutura principal distribua parte do tráfego entre nós auxiliares.

Avaliar estratégias como:

- Reverse proxy.
- Load balancing.
- Service discovery.
- Health checks.
- Circuit breakers.
- Consistent hashing quando aplicável.
- Cache distribuído.
- Replicação assíncrona.
- Roteamento baseado em capacidade.

O roteamento deverá considerar a saúde real dos nós.

Se um nó apresentar latência elevada, erros frequentes ou indisponibilidade, deverá perder prioridade ou ser removido temporariamente do balanceamento.

Não permitir que um nó externo receba operações para as quais não tenha autorização.

A autenticação e a autorização de usuários devem continuar sendo validadas por serviços confiáveis. Não confiar em decisões de segurança tomadas exclusivamente por um nó participante.

9. Sincronização e consistência

Não quero múltiplos bancos independentes aceitando alterações concorrentes sem uma estratégia de consistência.

Projetar uma arquitetura que diferencie:

- Dados transacionais.
- Dados de leitura.
- Cache.
- Eventos.
- Tarefas assíncronas.
- Arquivos e mídias.

A infraestrutura principal deve continuar sendo a autoridade transacional inicial.

Utilizar padrões como:

- Transactional Outbox.
- Event-driven architecture.
- Replicação assíncrona.
- Change Data Capture quando apropriado.
- Versionamento de eventos.
- Deduplicação.
- Controle de ordenação quando necessário.
- Reconciliação.

Avaliar cuidadosamente quais dados podem ser replicados e quais precisam permanecer exclusivamente na infraestrutura principal.

Não implementar multi-master de forma ingênua.

Qualquer evolução para escrita distribuída deverá apresentar uma estratégia formal de consenso, particionamento, conflitos, recuperação e garantias de consistência.

10. Modo de contingência local

Esta funcionalidade é prioritária.

Quero que a própria infraestrutura do Énóis consiga adicionar instâncias locais auxiliares para absorver tráfego emergencial.

Exemplo:

A infraestrutura principal está recebendo tráfego acima do esperado.

O Control Plane identifica a sobrecarga.

Os NODE_LOCAL disponíveis recebem tarefas e requisições compatíveis com suas capacidades.

O balanceador passa a distribuir parte da carga.

Quando a situação normaliza, o sistema reduz gradualmente a utilização dos nós auxiliares.

Também precisamos prever cenários de falha.

Se a instância principal ficar indisponível, os nós de contingência devem conseguir assumir as funções previamente preparadas.

Implementar modos operacionais:

- NORMAL: infraestrutura operando normalmente.
- HIGH_LOAD: distribuição ampliada de processamento.
- DEGRADED: redução de funcionalidades não essenciais.
- EMERGENCY: utilização prioritária dos nós de contingência.
- RECOVERY: retorno gradual à operação normal.

O sistema deve permitir definir quais funcionalidades continuam disponíveis em cada modo.

Não prometer disponibilidade total quando dependências críticas estiverem indisponíveis.

11. Modo de contingência distribuído

Além da infraestrutura local, permitir que nós externos previamente autorizados assumam funções emergenciais.

Exemplo:

A região principal sofre uma indisponibilidade.

Os nós disponíveis em outras regiões passam a atender operações que possam ser executadas sem depender da região afetada.

Para isso, planejar:

- Replicação geográfica.
- Recuperação de configurações.
- Distribuição de conteúdo.
- Health checks externos.
- Failover de DNS ou camada de roteamento.
- Recuperação de filas.
- Recuperação de sessões quando aplicável.
- Procedimentos de recuperação de dados.
- Prevenção de split-brain.

O Control Plane não poderá ser um ponto único de falha sem estratégia de recuperação.

Projetar a possibilidade de uma autoridade de controle redundante, com eleição ou promoção controlada e mecanismos que impeçam dois controladores conflitantes.

12. Painel administrativo da rede

Criar uma área administrativa denominada Énóis Network.

Ela deverá apresentar:

- Quantidade total de nós.
- Nós ativos.
- Nós indisponíveis.
- Nós em quarentena.
- Capacidade total disponível.
- CPU agregada.
- Memória agregada.
- Tráfego distribuído.
- Tarefas processadas.
- Filas pendentes.
- Latência entre regiões.
- Erros por nó.
- Histórico de disponibilidade.
- Versões instaladas.
- Alertas de segurança.

Cada nó deverá possuir uma página própria com:

- Identificação.
- Participante responsável.
- Localização declarada.
- Tipo de infraestrutura.
- Perfis habilitados.
- Recursos disponíveis.
- Recursos utilizados.
- Estado operacional.
- Histórico de atividade.
- Último heartbeat.
- Versão do runtime.
- Permissões concedidas.

Ações administrativas:

- Aprovar nó.
- Suspender nó.
- Colocar em quarentena.
- Revogar autorização.
- Atualizar runtime.
- Alterar capacidade permitida.
- Modificar perfis.
- Consultar logs.
- Inspecionar métricas.
- Remover nó da rede.

Todas as ações devem gerar registros de auditoria.

13. Interface para participantes

Criar uma experiência simples para quem deseja contribuir com a infraestrutura.

O participante deverá conseguir:

1. Solicitar autorização.
2. Receber suas credenciais de provisionamento.
3. Instalar o runtime.
4. Vincular seu servidor.
5. Consultar o estado do nó.
6. Visualizar a capacidade disponibilizada.
7. Consultar sua contribuição para a rede.
8. Atualizar sua instalação.
9. Desconectar voluntariamente sua infraestrutura.

Não expor informações sensíveis de outros participantes.

A interface deve explicar claramente quais recursos estão sendo utilizados e quais permissões foram concedidas.

O participante deve conseguir estabelecer limites de CPU, memória, armazenamento e banda.

A rede precisa respeitar esses limites.

14. Instalação simplificada

Criar um pacote oficial de instalação.

Avaliar:

- Docker Compose.
- Imagens OCI assinadas.
- Instalador Linux.
- Arquivos de configuração.
- Health checks.
- Atualização automatizada.
- Rollback.
- Backup das configurações.
- Diagnóstico automático.

O onboarding precisa ser reproduzível e documentado.

Um participante não deve precisar conhecer a arquitetura interna do Énóis para disponibilizar uma máquina.

15. Observabilidade e operação

Integrar a rede ao sistema de observabilidade existente.

Disponibilizar métricas individuais e agregadas.

Avaliar integração com Prometheus, Grafana, OpenTelemetry e ferramentas já utilizadas pela infraestrutura.

Criar alertas para:

- Nó indisponível.
- Certificado próximo da expiração.
- Falhas de autenticação.
- Aumento de latência.
- Uso excessivo de recursos.
- Fila acumulada.
- Versão incompatível.
- Comportamento suspeito.
- Divergência de sincronização.
- Falha de replicação.

Logs precisam ser estruturados, correlacionáveis e protegidos contra vazamento de dados pessoais e credenciais.

16. Governança da rede

A participação deve ser voluntária e autorizada.

Definir regras claras:

- Quem pode ingressar.
- Quem pode aprovar nós.
- Quais tipos de nós podem ser executados.
- Quais dados podem ser processados.
- Quais permissões cada perfil possui.
- Como funciona a suspensão.
- Como funciona a revogação.
- Como são tratados incidentes.
- Como ocorre a atualização de versões.

Um participante não pode ganhar autoridade administrativa sobre o Énóis simplesmente porque disponibiliza mais recursos.

Capacidade computacional não representa poder político ou administrativo sobre a rede.

A infraestrutura deve ser cooperativa, mas a governança precisa ser explícita.

17. Estratégia de implementação

Não implementar tudo de uma vez.

Primeiro, analisar profundamente o repositório atual do Énóis, a arquitetura dos serviços, banco de dados, autenticação, filas, infraestrutura, deploy, observabilidade e dependências.

Identificar quais componentes já podem ser distribuídos e quais precisam ser desacoplados.

Não inventar uma arquitetura paralela incompatível com o projeto existente.

Propor uma implementação incremental:

FASE 1 — Fundação

- Definição dos contratos entre nós.
- Node Runtime.
- Identidade criptográfica.
- Autorização.
- Heartbeat.
- Registro e revogação.
- Primeiro NODE_WORKER.

FASE 2 — Processamento distribuído

- Scheduler.
- Filas.
- Idempotência.
- Distribuição de tarefas.
- Monitoramento de capacidade.
- Retry e recuperação.

FASE 3 — Infraestrutura distribuída

- NODE_EDGE.
- NODE_MEDIA.
- Cache.
- Balanceamento.
- Distribuição de conteúdo.
- Réplicas de leitura.

FASE 4 — Contingência local

- NODE_LOCAL.
- Escalonamento automático.
- Modos de operação.
- Failover.
- Recuperação gradual.

FASE 5 — Rede cooperativa

- Onboarding de participantes externos.
- Instalação simplificada.
- Gestão de permissões.
- Painel Énóis Network.
- Distribuição geográfica.

FASE 6 — Resiliência avançada

- Control Plane redundante.
- Recuperação regional.
- Replicação geográfica.
- Estratégias contra split-brain.
- Testes de desastre.
- Chaos engineering.

Cada fase deve entregar algo funcional, testável e utilizável em produção.

18. Testes obrigatórios

Criar testes que simulem:

- Entrada de um novo nó.
- Nó com certificado inválido.
- Nó comprometido.
- Nó indisponível durante uma tarefa.
- Nó tentando executar uma operação não autorizada.
- Nó com recursos esgotados.
- Perda de conectividade.
- Falha do Control Plane.
- Falha da infraestrutura principal.
- Sobrecarga simultânea de múltiplos serviços.
- Recuperação após indisponibilidade.
- Divergência de dados replicados.
- Duplicação de eventos.
- Atualização malsucedida.
- Revogação durante processamento.

Validar que um participante malicioso não consiga acessar dados de outros participantes, comprometer o banco principal ou executar operações fora de suas permissões.

Criar testes de carga para verificar se a distribuição realmente melhora a capacidade de atendimento.

19. Entregáveis

Antes de implementar, apresentar:

1. Diagnóstico da arquitetura atual.
2. Proposta de arquitetura distribuída.
3. Diagramas de componentes e comunicação.
4. Modelo de confiança e ameaças.
5. Contratos de comunicação entre nós.
6. Modelo de identidade e autorização.
7. Estratégia de sincronização.
8. Estratégia de contingência.
9. Plano de implementação incremental.
10. Estimativa de impacto na infraestrutura atual.

Depois da aprovação, iniciar a implementação respeitando as fases.

Documentar decisões arquiteturais importantes em ADRs.

Não realizar migrações destrutivas sem aprovação.

Não quebrar funcionalidades existentes.

Não adicionar dependências pesadas sem justificativa.

Não implementar consenso distribuído, criptografia própria ou protocolos proprietários sem necessidade comprovada.

20. Resultado esperado

Quero que o Énóis possa crescer sem depender exclusivamente de uma única máquina, VPS, provedor ou região.

Quero que uma pessoa autorizada consiga disponibilizar um servidor em qualquer lugar do mundo e ajudar a sustentar a plataforma.

Quero que a infraestrutura local possa crescer horizontalmente com máquinas comuns.

Quero que o processamento seja distribuído de forma inteligente, segura e transparente.

Quero que a rede consiga sobreviver a falhas individuais, reduzir o impacto de ataques e continuar oferecendo serviços mesmo quando parte da infraestrutura estiver indisponível.

E quero que isso seja construído com engenharia séria, sem criar uma falsa descentralização que na prática apenas multiplique os pontos de falha.

A visão final: transformar o Énóis em uma plataforma sustentada por uma rede cooperativa de infraestrutura, na qual cada servidor autorizado contribui com uma parte da capacidade coletiva.

Uma rede que cresce conforme as pessoas decidem participar.

Uma infraestrutura que não depende de um único lugar para existir.

É nóis.