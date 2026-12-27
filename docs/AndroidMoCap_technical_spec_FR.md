# AndroidMoCap — Spécification technique

*🇬🇧 English version: [AndroidMoCap_technical_spec.md](AndroidMoCap_technical_spec.md)*

*Document de référence sur l'architecture et l'implémentation courantes. Décrit comment l'app est
construite, avec le niveau de détail technique -- pas un journal, pas d'historique de décisions, pas
de feuille de route. Pour le périmètre fonctionnel côté utilisateur, voir
`AndroidMoCap_functional_spec_FR.md`.*

## 1. Vue d'ensemble

Application Android native (Kotlin, Jetpack Compose), architecture en couches, un seul écran
(caméra plein écran + overlays Compose), MVVM avec un `MainViewModel`/`MainUiState` central.

```
app/src/main/java/com/guyiome/androidmocap/
  MainActivity.kt      Permission caméra, point d'entrée Compose
  capabilities/         Capacités de l'appareil (classe de performance, cœurs, RAM, thermal)
  tracking/             Sélection de palier, wrapper MediaPipe Face Landmarker, maths de rotation
  camera/                Pilotage CameraX (caméra frontale -> MPImage, pool de bitmaps)
  sensors/               Orientation du téléphone, icônes HUD, batterie
  network/               Envoi OSC/UDP (VMC), UDP (iFacialMocap), WebSocket (API Plugin VTube
                          Studio) + le registre de formules ARKit -> VBridger
  settings/              Persistance des réglages (DataStore)
  logging/               Journal gardé sur l'appareil, partageable depuis les réglages
  ui/                    ViewModel + écrans Compose (HUD, réglages, overlay mesh)
```

Stack : Kotlin, AGP 9.x, Jetpack Compose, CameraX, MediaPipe Tasks Vision (Face Landmarker), JavaOSC
(protocole VMC), nv-websocket-client + kotlinx.serialization (API Plugin VTube Studio), AndroidX
DataStore (Preferences).

`minSdk = 30` (Android 11), `targetSdk = 37`, `compileSdk = 37.2` (Compose 1.13 exige au moins
37.1).

## 2. Pipeline de capture

`CameraController` pilote CameraX en deux usages séparés : `ImageAnalysis` fournit les frames à
MediaPipe, `Preview` est l'aperçu affiché. Les deux restent liés dès le démarrage. En mode économie
d'énergie, l'aperçu perd seulement sa surface : la caméra cesse de le produire sans refaire sa
session, ce qui figerait l'avatar. Lui rendre sa surface en refait une partie, d'où environ 0,15 s
sans image à la sortie de ce mode.

CameraX convertit chaque image en RGBA et la tourne dans le sens de l'affichage. Par frame acceptée
(après filtrage du débit cible, voir §3) : copie dans un `Bitmap` d'un pool réutilisé (évite une
allocation par frame ; par `copyImage()`, car les lignes livrées par CameraX peuvent être plus
longues que l'image), puis passage à `FaceLandmarkerHelper.detectAsync`, qui y joint la direction du
haut de l'image, lue sur le capteur d'orientation (voir §6).

MediaPipe tourne en mode `VIDEO`, une image à la fois sur un thread dédié
(`tracking/LatestFrameWorker.kt`, pur et testé en JVM) : pendant un calcul, seule la dernière image
en attente est gardée. Le bitmap est suivi par timestamp de frame et repris dans le pool via
`releaseFrame()` une seule fois, que son image ait été analysée ou écartée, même après une erreur.
Le pool en dépend : il compte au plus trois bitmaps (un en cours d'analyse, un en attente, un qu'on
remplit), et un bitmap jamais rendu serait une place perdue pour de bon.

`FaceLandmarkerHelper` tente d'abord le délégué GPU si `TierConfig.preferGpuDelegate`, et retombe
sur CPU en cas d'échec d'initialisation. Les programmes GPU compilés sont gardés en cache d'un
lancement à l'autre (`tracking/GpuKernelCache.kt`) : là où le pilote graphique le permet, le
chargement du modèle passe de plusieurs secondes à une demi-seconde environ. MediaPipe refuse le GPU
si le fichier de cache ne peut pas être écrit, d'où un second essai GPU sans cache avant le repli
sur CPU. Sortie par frame (`FaceTrackingResult`) : liste des blendshapes (`BlendshapeScore`),
matrice/angles de rotation de tête, angles de regard par œil (calculés en fonction pure,
`computeEyeGazeDegrees`, testable en JVM), et le mesh de 478 points (consommé aussi par la
correction du clignement par EAR ci-dessous).

**Fiabilisation du clignement** : `tracking/EyeAspectRatio.kt` calcule un Eye Aspect Ratio
géométrique par œil à partir du mesh. Le blendshape `eyeBlink` de MediaPipe fuit d'un œil vers
l'autre (un clin d'œil délibéré remonte aussi le score de l'autre œil) --
`tracking/EyeBlinkCorrection.kt` atténue le score d'un œil quand son EAR indique qu'il est encore
largement ouvert, appliqué dans `MainViewModel.handleTrackingResult()` avant tout envoi réseau ou
affichage. `OneEuroFilter` lisse l'ouverture tirée de l'EAR (coupure adaptative : une dérive lente
est fortement lissée, un vrai clignement passe sans retard perceptible) pour ne pas confondre une
dérive du suivi de landmarks pendant une fermeture tenue avec une vraie réouverture. La référence
"fermé" (`AdaptiveEarFloor`) est auto-adaptative par œil plutôt qu'une constante fixe : un seuil
mesuré face caméra ne tient pas à d'autres angles de prise de vue. Quand la détection expérimentale
des clins d'œil, des joues et de la langue est active (§7), elle remplace une partie des blendshapes
juste après cette correction.

**Ouverture de la bouche** : le modèle d'expressions de MediaPipe ne reçoit que des points à plat, et
perd `jawOpen` quand la tête tourne : bouche grande ouverte, 57 % de face mais 15 % entre 30 et 50°.
Il ouvre aussi une bouche fermée, joues gonflées ou visage couché dans l'image. `tracking/JawOpen.kt`
la lit plutôt sur l'écart entre les lèvres, rapporté à la taille du visage (`FaceFrame.scale`) :
tourner la tête resserre les largeurs, pas les hauteurs. Mesuré le 25 décembre 2026 avec quatre
caméras filmant le même instant : accord de 0,79 avec la vue de face, contre 0,68. Limite connue : un
sourire à pleines dents compte comme une légère ouverture. Appliqué en dernier, avant le mode miroir,
car les deux détections de la langue sont réglées sur le `jawOpen` de MediaPipe.

**Visage au repos** : un visage détendu ne vaut jamais zéro pour MediaPipe, ni la même chose des deux
côtés : il voit toujours l'œil gauche plus fermé et plus plissé, même dans une image en miroir.
Pendant les deux dernières secondes du compte à rebours de la mise à zéro, `tracking/RestingFace.kt`
mesure chaque blendshape (la valeur du milieu sur 30 images, donc un clignement ne compte pas), puis
le retire de ce qui est envoyé. Le regard droit devant devient le centre (`tracking/Gaze.kt`) : des
lunettes, un reflet de lampe ou une caméra de côté le décalent en permanence. Gardé en mémoire seulement, comme la pose neutre. Le
calibrage automatique sur la première pose ne le mesure pas : l'utilisateur est peut-être en train de
parler.

Le bouton de calibrage (`MainHud`) se teinte en rouge si une dérive de la pose calibrée est détectée
(visage au repos mais pose qui ne revient pas près de zéro, ou perte de détection du visage puis
redétection) -- purement informatif, jamais d'action automatique, se résout uniquement par un
nouveau calibrage explicite. Logique pure et testée en JVM :
`tracking/CalibrationAnomaly.kt`/`BlendshapeStability.kt`.

## 3. Sélection de palier (`TrackingTier`)

`DeviceCapabilityDetector.detect()` établit une photo des capacités de l'appareil (classe de
performance officielle Android si disponible, nombre de cœurs, RAM totale) au démarrage.
`TrackingTierSelector` en déduit un palier :

- **`STANDARD`** -- appareils haut de gamme (classe de performance 31 ou plus ; si aucune n'est
  déclarée, au moins 8 cœurs et 6 000 Mo de RAM), délégué GPU, débit cible de 30 fps.
- **`COMPATIBLE`** -- tous les autres appareils, délégué CPU, débit cible de 20 fps. Environ 15 en
  pratique : la caméra en livre 30 réguliers, et une frame sur deux est ignorée.

Le débit cible (`targetFps`) par palier est appliqué dans `CameraController.processFrame()` : les
frames en trop sont ignorées avant toute allocation ou copie, avant même d'atteindre MediaPipe.
`isFrameDue()` accepte une frame jusqu'à un quart d'intervalle en avance : une caméra qui tourne
exactement au débit cible en livre certaines quelques millisecondes trop tôt, et les refuser ferait
perdre jusqu'à la moitié du débit. À la caméra elle-même, l'app demande 30 fps quel que soit le
palier, aussi réguliers qu'elle le permet (`steadyFrameRate()`) : par défaut, CameraX la laisse
ralentir d'elle-même en lumière faible. Logique pure et testée en JVM : `tracking/FramePacing.kt`.

`DeviceCapabilityDetector.isThermalThrottling()` (surveille `PowerManager.currentThermalStatus`) est
sondée en continu pendant la capture (`MainViewModel.startThermalPolling()`, toutes les 5 secondes,
actif entre `ON_START`/`ON_STOP`) : en cas de chauffe, le débit cible est réduit de moitié (plancher
10 fps) via `CameraController.setTargetFps`, et remonte automatiquement dès que la chauffe retombe.
Volontairement limité au débit cible -- le délégué GPU/CPU ne change jamais à chaud, seul un
changement de palier complet (jamais fait en cours de session) y toucherait. Logique pure et testée
en JVM : `tracking/ThermalThrottle.kt` (`ThermalThrottleState.next()`).

À côté du sélecteur de palier manuel (`tierOverride`, diagnostic uniquement), un panneau de mocks de
debug caché (`AdvancedSettingsScreen`, déverrouillé par tap multiple sur la ligne de version de
l'app) permet de forcer deux comportements difficiles à déclencher naturellement sur un appareil
donné : throttling thermique (en direct) et délégué GPU indisponible (au prochain lancement, même
contrainte que `tierOverride` -- voir §5).

## 4. Protocoles réseau

### Permission d'accès au réseau local (Android 17+)

Android 17 (API 37) a fait de l'accès au réseau local une permission d'exécution,
`ACCESS_LOCAL_NETWORK`, obligatoire pour les apps ciblant l'API 37 -- ce qui est le cas ici. Les
apps ciblant l'API 36 ou moins continuent de l'obtenir implicitement via `INTERNET`. La restriction
couvre les connexions TCP entrantes et sortantes **ainsi que l'envoi *et* la réception UDP** : elle
concerne donc les trois protocoles ci-dessous, pas un seul. Seule la vérification de mise à jour y
échappe, car elle sort sur Internet et non sur le réseau local.

`LocalNetworkPermission` porte le seuil de version (`isEnforcedOn`, pure et testée en JVM) et le
contrôle d'octroi. Le filtre vit dans `MainViewModel`, en tête des trois fonctions de connexion, et
non dans l'UI : chaque connexion a plusieurs points d'entrée, et seule la *connexion* doit être
filtrée -- se déconnecter n'a jamais besoin de la permission, distinction que l'UI ne peut pas
faire sans dupliquer la logique de `toggleActiveConnection()`. Une tentative refusée est mémorisée
puis rejouée à l'identique une fois la permission accordée.

### VMC/OSC (`VmcOscSender`)

Cible : Blender, Unity -- pas VTube Studio (qui ne reçoit pas le protocole VMC/OSC en entrée). Un
`OSCBundle` unique par frame envoyée, regroupant un message `/VMC/Ext/Blend/Val` par blendshape
(~52) suivi d'un `/Apply` -- un seul appel réseau par frame plutôt qu'un paquet UDP par blendshape.
IP/port cible saisis manuellement côté app (le téléphone est l'émetteur, il doit connaître sa
destination).

Détection de déconnexion best-effort (socket `connect()`-é + sonde `receive()` dédiée) : repose sur
la délivrance d'un paquet ICMP "port injoignable", non garantie selon la configuration réseau --
l'icône "connecté" peut donc rester allumée même sans récepteur actif sur certains réseaux.
N'affecte jamais l'envoi lui-même (best-effort, jamais bloquant).

Quand plus personne n'écoute, ou quand le réseau échoue depuis une seconde, l'envoi retente tout
seul : un socket neuf toutes les 3 secondes, jusqu'à ce que le récepteur revienne ou que
l'utilisateur annule (`network/UdpTargetWatch.kt`, pur et testé). Il en faut un neuf : un socket
connecté reste attaché au réseau du moment, et après une coupure de Wi-Fi il échoue pour toujours,
même le Wi-Fi revenu (`network/UdpSendFailures.kt`, pur et testé).

### iFacialMocap/UDP (`IFacialMocapSender`)

Cible : VBridger. Modèle inversé : le téléphone écoute passivement et affiche sa propre IP locale
dans les réglages ; c'est VBridger qui initie la connexion vers cette IP. Aucune saisie réseau
requise côté téléphone pour ce chemin. Même détection de déconnexion best-effort que VMC ci-dessus,
même limite. Après une coupure de Wi-Fi, l'envoi reprend vers le même PC avec un socket neuf.

### VTube Studio Plugin API (`VTubeStudioSender`)

Cible : VTube Studio, en direct, via son API Plugin propriétaire (WebSocket JSON, port 8001 par
défaut) plutôt que VMC/OSC. Le téléphone est client WebSocket vers l'IP/port du PC (comme VMC, pas
comme iFacialMocap). Cycle de connexion en plusieurs étapes asynchrones (`VTubeStudioConnectionState`,
pur et testé) : ouverture du socket, authentification (jeton persisté après un premier popup
d'autorisation utilisateur dans VTube Studio, réutilisé aux connexions suivantes -- avec retry
automatique via un nouveau popup si le jeton stocké est refusé/révoqué, plus un bouton manuel
"Oublier le jeton" dans l'écran Connexion), création d'un paramètre personnalisé par formule du
groupe actif (voir plus bas -- une collision de nom avec un autre plugin déjà connecté, ex.
VBridger, n'interrompt pas toute la connexion, seul ce paramètre est perdu), puis injection des
valeurs à chaque frame (`InjectParameterDataRequest`). Encodage/décodage JSON pur et testé
(`VTubeStudioProtocol.kt`) via kotlinx.serialization (`encodeDefaults = true` impératif -- voir son
kdoc) ; transport WebSocket via **nv-websocket-client** (`VTubeStudioSender.kt`, seule pièce non
testable en JVM) -- pas OkHttp, qui propose systématiquement l'extension `permessage-deflate` sans
réglage public pour la désactiver, incompatible avec le serveur `websocket-sharp` de VTube Studio.
Les paramètres créés ne sont pas automatiquement reconnus par un modèle Live2D existant --
l'utilisateur doit les mapper une fois dans l'éditeur de paramètres de VTube Studio.

**Images en retard et connexions perdues** -- VTube Studio répond à chaque image injectée. Quand
quatre d'entre elles attendent leur réponse, l'app saute les suivantes au lieu de les mettre en file
(`network/PendingInjections.kt`, pur et testé) : la file de la bibliothèque n'a pas de limite, et
après 10 secondes sans lecture côté PC, l'avatar rejouait 289 vieilles images en accéléré. Sans
réponse depuis 8 secondes, la connexion est considérée comme perdue. Une connexion perdue après
avoir marché est retentée toutes les 3 secondes, jusqu'à ce qu'elle revienne ou que l'utilisateur
annule ; une première connexion qui échoue et une autorisation refusée ne le sont pas. Ce sont les
images analysées qui déclenchent ces essais, sans minuterie : app en arrière-plan, ils s'arrêtent
avec la caméra.

**Traduction des paramètres équivalents à VBridger** (`network/VBridgerFormulas.kt`, optionnelle via
`ConnectionSettingsStore.vtsUseVBridgerTranslation`, désactivée par défaut). Une seule liste
unifiée de formules nommées (`VtsParameterFormula` : nom du paramètre de sortie, besoin ou non de
`ParameterCreationRequest`, et une fonction de calcul `(blendshapes, headEulerDegrees) -> Float`)
modélise à la fois les 52 blendshapes ARKit bruts (en formules identité triviales) et 28 formules
composites reproduisant le panneau `AdvancedARKitSettings` de VBridger lui-même (`FaceAngleX/Y/Z`,
`MouthSmile`, `EyeOpenLeft/Right`...) -- un seul mécanisme plutôt que deux, pour qu'un futur écran
d'édition des formules (pas encore construit) n'impose pas de restructuration. `activeFormulas
(useVBridgerTranslation)` est **exclusif, pas additif** : soit les 52 formules brutes, soit les 28
composites, jamais les deux, cohérent avec ce que VBridger lui-même envoie à VTube Studio (son
propre jeu composite seul, jamais les blendshapes bruts en plus). Chaque formule du groupe actif
demande une création de paramètre de façon uniforme, y compris les composites -- la répartition
exacte native/plugin des paramètres VTube Studio n'a pas pu être établie de façon fiable depuis la
documentation disponible, donc une tentative de création est faite pour toutes ; un échec sur un
paramètre déjà natif est toléré de la même façon qu'une collision de nom (voir ci-dessus). Les
formules composites ne portent aucune logique de miroir propre -- `mirrorModeEnabled` (appliqué une
seule fois, en amont, dans `MainViewModel`) décide de façon uniforme pour tous les champs envoyés à
tous les protocoles réseau, mode traduction compris. Un écran en lecture seule
(`ui/VtsFormulasScreen.kt`) liste précisément les noms de paramètres actuellement envoyés, reflétant
le groupe actif.

Nécessite `res/xml/network_security_config.xml` (`<base-config cleartextTrafficPermitted="true">`,
référencé depuis `AndroidManifest.xml`) : les bibliothèques WebSocket respectent la politique de
sécurité réseau d'Android (trafic non chiffré bloqué par défaut depuis l'API 28), contrairement au
`DatagramSocket` brut utilisé par VMC/iFacialMocap, qui n'y est pas soumis.

Les trois protocoles (VMC, iFacialMocap, VTube Studio) sont mutuellement exclusifs à l'exécution
(un seul `ConnectionType` actif), choix persisté via `ConnectionSettingsStore`.

## 5. Persistance des réglages

`AppSettingsStore` et `ConnectionSettingsStore` (DataStore Preferences) : seuil de batterie faible,
mode économie d'énergie (activation + délai), overlay du mesh, mode miroir, type de connexion et
cible réseau (IP VMC, IP + jeton d'authentification VTube Studio + `vtsUseVBridgerTranslation`, voir
§4), et -- optionnellement -- la sélection de blendshapes affichés sur l'écran principal. Cette
dernière reste non persistée par défaut (remise à zéro à chaque lancement), mais un réglage dédié
(`persistBlendshapeSelectionEnabled`) permet de la conserver d'une session à l'autre.

`AppSettingsStore.blendshapeWeights` (une `floatPreferencesKey` par blendshape, défaut 1.0 pour
toute entrée absente) contient le gain par blendshape réglé dans `BlendshapesScreen` (de 0,5 à 2).
`applyBlendshapeWeights()` (`tracking/BlendshapeWeighting.kt`) l'applique juste après le mode miroir
et borne le résultat entre 0 et 1 : le panneau affiché et les protocoles réseau partagent la même
valeur pondérée. `resetBlendshapeWeights()` supprime les clés plutôt que de les réécrire, donc une
entrée jamais réglée et une entrée juste réinitialisée sont indiscernables.

Le mock de debug persisté (`debugForceGpuUnavailable` -- voir §3) suit exactement le même patron que
`tierOverride` : lu une seule fois au lancement, un changement ne s'applique qu'au redémarrage
suivant. L'autre mock (throttling thermique) est volontairement absent de ce store -- bascule de
session active en direct, pas un réglage de lancement. Un palier forcé enregistré sous le nom
`OPTIMAL` par une ancienne version est relu comme `STANDARD`
(`TrackingTierSelector.fromSavedName()`).

## 6. Contraintes non-fonctionnelles

**Portrait verrouillé** -- l'app est verrouillée en orientation portrait, et CameraX tourne l'image
analysée dans le sens de l'affichage. Limite connue : à partir d'Android 16 (API 36), les
restrictions d'orientation déclarées par une app sont ignorées par défaut sur les écrans de largeur
minimale ≥ 600dp (tablettes) ; Android 17 (API 37) supprime l'option de désactivation manifeste --
affecte la mise en page des réglages sur tablette récente, confirmé sans crash ni casse
fonctionnelle sur une vraie tablette (15 août 2026), mais pas encore adapté visuellement à
l'orientation système.

**Téléphone à l'horizontale** -- l'affichage restant en portrait, le visage est alors couché dans
l'image, position dans laquelle MediaPipe le trouve mal. L'app indique donc à MediaPipe où est le
haut de chaque image (`RotationMath.uprightQuarterTurns()`, transmis par `ImageProcessingOptions`),
lu sur le capteur d'orientation (`DeviceOrientationTracker`), avec une bascule à 55° plutôt que 45°
contre les allers-retours. Landmarks et pose de tête restent dans le repère de l'image reçue : rien
ne change en aval. Limite restante : les blendshapes sont toujours calculés sur un visage couché, et
un œil est alors lu plus fermé que l'autre. La détection expérimentale des clins d'œil, des joues et
de la langue (§7) compense cet écart.

**Mouvement du téléphone** -- MediaPipe donne la pose de tête par rapport à la caméra. Le roulis du
téléphone depuis le calibrage (tourné comme un volant) en est retranché
(`RotationMath.composeCalibratedEuler()`), mais ni son inclinaison (d'avant en arrière) ni son
pivotement (de gauche à droite) : la pose de MediaPipe n'en reflète que 30 à 50 %, et les retrancher
en entier ferait pencher l'avatar à la place. Un changement significatif de l'un ou de l'autre en
cours de session nécessite un nouveau calibrage explicite pour que la pose de tête reste cohérente,
de même qu'un affichage qui tourne avec l'appareil (tablette, écran partagé).

**Budget batterie/chauffe** -- préoccupation centrale de plusieurs choix d'implémentation : pool de
bitmaps, throttling du débit par palier, mode économie d'énergie qui coupe l'aperçu affiché sans
couper le tracking. Le mesh de 478 points est extrait à chaque frame que l'overlay soit actif ou
non -- coût jugé négligeable, MediaPipe calculant ces points en interne de toute façon. Toute
fonctionnalité ajoutée (notamment les cascades de détection expérimentales) est évaluée à cette
aune, avec un avertissement utilisateur si l'appareil montre des signes de throttling.

**Cycle de vie** -- capteurs (orientation, batterie) et sondage thermique alignés sur le cycle de
vie réel de l'Activity (`ON_START`/`ON_STOP`), pas seulement sur la composition Compose, pour éviter
une écoute inutile quand l'app passe en arrière-plan sans être détruite. Le chargement du pipeline
de tracking (palier, modèles MediaPipe) n'y est pas lié : il n'a lieu qu'une fois, dans
`viewModelScope` et hors du thread principal pour ses étapes bloquantes, et survit à une recréation
de l'Activity (langue, rotation d'une tablette). `rebindTrackingPipeline()` ne rattache alors à la
nouvelle Activity que la caméra, le capteur d'orientation et le sondage thermique. Les changements
que Compose suit tout seul n'entraînent plus cette recréation (`android:configChanges` : thème
sombre, taille du texte, taille de la fenêtre, clavier), car elle redémarre la caméra : l'avatar se
figeait jusqu'à 1,1 s et les menus ouverts se refermaient.

**Découplage état chaud / état froid** -- `MainUiState` (réglages, connexion, calibration -- change
rarement) est séparé du flux `trackingFrame` (blendshapes, latence, détection -- change à 15-30 Hz)
pour limiter la recomposition Compose aux seuls composants qui ont réellement besoin des mises à
jour par frame.

**Écran de chargement au démarrage** -- `MainUiState.isInitializing` (défaut `true`, remis à `false`
en toute dernière instruction d'`initializeTracking()`) pilote `ui/LoadingScreen.kt` dans
`MainScreen`, affiché à la place de l'aperçu caméra/HUD le temps que le palier soit choisi, que le
modèle MediaPipe charge, et que la source caméra soit construite. Barre de progression
volontairement indéterminée -- aucun jalon intermédiaire réel n'existe pour en nourrir une
déterminée.

**Empilement des écrans de réglages et clic-traversant** -- chaque écran de réglages et
sous-catégorie reste composé en dessous de l'écran actif (booléens dans `MainScreen`, jamais
démonté) plutôt que de le remplacer, pour que le retour révèle l'écran du dessous sans le
reconstruire. La racine plein écran de chaque écran superposé consomme les événements tactiles via
`Modifier.blockClicksBehind()` (`ui/ClickBlocking.kt`) -- sans ça, un tap sur une zone vide d'un
sous-écran retombait sur l'écran empilé en dessous. Une exception : l'écran de calibration de la
langue tirée laisse voir l'image de la caméra, donc le HUD et les écrans du dessous sont retirés
tant qu'il est ouvert.

## 7. Dépendances externes et limites connues

**Télémétrie MediaPipe, neutralisée** -- `com.google.mediapipe:tasks-vision` tire
`com.google.android.datatransport`, qui enregistre un backend « cct » (Google Cloud Client
Telemetry) et envoie des événements d'usage à Google. Le manifeste retire le `meta-data` qui
*enregistre* ce backend : le runtime ne sait plus résoudre ce nom, les événements sont abandonnés
avant tout appel réseau, et rien ne disparaît du classpath. Exclure la dépendance Gradle a été
écarté (cela retirerait des classes que MediaPipe référence, troquant un appel réseau contre un
`NoClassDefFoundError`), de même que retirer les composants d'ordonnancement
(`IllegalArgumentException: No such service`). **Tout cela repose sur un nom de backend : si une
montée de version de `tasks-vision` le change, le retrait devient silencieusement inopérant.** À
revérifier à chaque bump en cherchant `CctTransportBackend` dans le logcat -- rien ne doit
apparaître.

**MediaPipe Face Landmarker** -- modèle `.task` téléchargé manuellement (non versionné, trop
volumineux), mode `VIDEO`, sortie de 52 blendshapes ARKit. Limitation structurelle du modèle :
`tongueOut` n'est jamais restitué de façon fiable (la langue n'existe pas dans la topologie du mesh
de landmarks, qui ne modélise que la surface visible du visage) ; `cheekPuff` est également peu
fiable en pratique mais pour une raison différente (déformation de surface bien présente dans le
mesh, manque de couverture du modèle plutôt qu'impossibilité structurelle). Les deux détections
expérimentales ci-dessous, désactivées par défaut, y remédient.

**Détection des clins d'œil, des joues et de la langue** -- trois petits réseaux de convolution
propres à l'app (44 209, 62 651 et 73 821 poids) lisent directement l'image de la caméra. Ils sont calculés
en Kotlin pur (`tracking/SmallConvNet.kt`), sans bibliothèque ni délégué GPU, et leurs poids
(`learned_eyes.bin`, `learned_mouth.bin`, `learned_gaze.bin`) sont versionnés avec le code. `tracking/FaceRegions.kt`
repère un carré par œil et un pour le bas du visage, alignés sur le visage (`FaceFrame.kt`) : ils ne
dépendent pas de la tenue du téléphone. Le réseau des yeux lit les deux yeux, le gauche en miroir,
avec les clignements vus par MediaPipe et l'angle sous lequel la caméra voit le visage. Celui du
bas du visage demande plus de deux fois le calcul des deux yeux : il tourne sur son propre thread et sa réponse
sert à une image suivante, pour ne pas retarder le tracking. Mesuré le 24 décembre 2026 : 7 ms de
plus par image sur un ROG Phone II, 3 ms sur un RedMagic 11 Pro, et 20 à 32 % d'un cœur de
processeur, avant l'ajout du réseau du regard.

`tracking/LearnedGazeNet.kt` lit ensemble les deux mêmes carrés des yeux, avec le regard de MediaPipe, et
rend un seul regard pour les deux yeux, en se fiant davantage à l'œil dont il est le plus sûr. Lunettes
et reflets décalent le regard de MediaPipe de 5 à 13°, et il ne suit qu'un quart d'un regard vers le
haut ou le bas. Ce réseau a appris sur la vraie position d'un point suivi des yeux sur un écran, filmé
par quatre caméras. Sans ses poids, le regard reste celui de MediaPipe.

`tracking/LearnedExpressions.kt` traduit ces réponses en blendshapes, après la correction du
clignement (§2) et avant le mode miroir. `tracking/EyeClosure.kt` décide quand un œil se ferme. Un
clignement des deux yeux se voit tout de suite et dure au moins 120 ms, pour qu'une app qui lisse encore
les paupières ait le temps de les fermer ; dans une pièce sombre, le réseau peut se contenter d'hésiter si
MediaPipe voit les deux paupières tomber d'un coup. Sinon, les deux paupières bougent ensemble tant qu'un œil fermé à côté d'un œil grand ouvert n'a pas duré assez
pour être un clin d'œil. De face, un œil ne se ferme que si MediaPipe en voit aussi un signe, sauf un clin d'œil dont le réseau
est vraiment sûr (vu d'en dessous, MediaPipe en ratait la moitié) ; de 20 à
28° de rotation de tête le réseau décide seul, car MediaPipe y rate des clins d'œil ; au-delà, il faut
un signe sur l'œil le plus proche de la caméra. Plus la tête tourne, se lève ou se baisse, plus le
réseau doit être sûr : mieux vaut un clignement perdu qu'un œil fermé à tort. Au-delà de 30°, l'œil le
plus loin, à moitié caché par le nez, suit progressivement l'autre. Ce que rendent le réseau et
MediaPipe yeux ouverts, qui dépend de la lumière et de la caméra, est mesuré pendant la première
seconde, puis à chaque mise à zéro. Pour le bas du visage, la valeur du
milieu des trois dernières réponses écarte les images isolées. `tracking/LearnedTongue.kt` demande un
réseau très sûr quand les lèvres sont fermées, et un dixième de seconde de certitude avant de sortir la
langue. Pendant un clin d'œil, `tracking/WinkGaze.kt` garde le regard où il était, puis lui fait suivre le
seul œil ouvert : un œil fermé fausse le regard des deux. Les paupières mi-closes et le
plissement viennent toujours de MediaPipe, avec la même valeur des deux côtés. Les réseaux ont
appris sur des poses filmées par quatre caméras synchronisées, celui des yeux aussi sur des copies
assombries et floutées, celui du bas du visage aussi dans une pièce sombre éclairée par un seul écran
(de face, un écran clair efface les ombres qui trahissent une joue gonflée), sur un **seul visage** : d'où le
classement en "expérimental". Sur un deuxième (27 décembre 2026), clins d'œil, langue et regard ont
tenu, pas les joues gonflées. Quand cette détection
est active, celle qui suit n'est pas utilisée.

**Détection de la langue tirée** -- mitigation applicative pour `tongueOut`, construite en dehors du
mesh : une porte grossière sur le blendshape `jawOpen` existant, suivie de la classification d'une
image de la bouche. Cette image, un carré aligné sur le visage, est découpée et redressée
(`tracking/LipLandmarks.kt`, `FaceCropBitmap.kt`), décrite par l'`ImageEmbedder` de MediaPipe
(second modèle, `image_embedder.tflite`, lui aussi téléchargé manuellement, chargé seulement si la
détection est activée), puis notée par un petit modèle linéaire (régression ridge,
`TongueEmbeddingClassifier.kt`). Ce modèle est appris sur une calibration personnelle en trois
poses : langue dehors, langue rentrée, bouche grande ouverte langue rentrée. La calibration est à
refaire si le téléphone a bougé, car le score se décale avec la position de la caméra ; celles
enregistrées par d'anciennes versions sont ignorées (`TongueCalibrationStore`). Une heuristique de
couleur (`tracking/MouthColorAnalysis.kt`) existe aussi dans le pipeline mais reste purement
diagnostique.

`tongueOut` est envoyé aux protocoles réseau une fois la calibration faite, avec un anti-rebond :
deux classifications consécutives pour le confirmer, et un relâchement quand une classification
donne clairement la langue rentrée, quand la bouche se ferme, ou après une seconde environ sans
nouvelle confirmation. La valeur envoyée ne retombe que 0,3 s plus tard
(`tracking/TongueOutDisplaySmoothing.kt`). Le risque résiduel de faux positif isolé est assumé.

**JavaOSC** -- implémentation du protocole OSC utilisé pour VMC.

**nv-websocket-client** -- client WebSocket utilisé par `VTubeStudioSender` pour l'API Plugin de
VTube Studio, plutôt qu'OkHttp : OkHttp propose systématiquement l'extension `permessage-deflate`,
sans réglage public pour la désactiver, incompatible avec le serveur `websocket-sharp` de VTube
Studio.

**kotlinx.serialization** -- encodage/décodage JSON pur pour le protocole de l'API Plugin VTube
Studio (`VTubeStudioProtocol.kt`), préféré à `org.json` (déjà présent dans le SDK Android) car ce
dernier n'est qu'un stub sous le runner de tests JVM de ce projet (pas de Robolectric configuré) --
casserait la convention "fonctions pures testables en JVM" suivie partout ailleurs.

**androidx.appcompat** -- requis uniquement pour `AppCompatActivity`/`AppCompatDelegate`, le
sélecteur de langue en-app (voir §11) ; le reste de l'UI (Compose/Material3) ne s'appuie sur aucun
composant de support classique.

## 8. Tests

Suite de tests unitaires JVM pur (`app/src/test/`, aucune dépendance Android/Robolectric),
`./gradlew testDebugUnitTest`. Philosophie : extraire en fonctions pures et testables tout calcul
qui ne dépend pas directement du framework Android/MediaPipe/CameraX -- exemples : `RotationMath`
(conversions matrice/Euler, roulis du téléphone, direction du haut de l'image),
`computeEyeGazeDegrees`, `isFrameDue` et `steadyFrameRate` (§3), `LatestFrameWorker` (§2),
`SmallConvNet` et `trainTongueClassifier` (§7), `VBridgerFormulas` (le registre de formules ARKit ->
VBridger, §4).
Détail fonction par fonction, avec les raisons explicites de ce qui n'est volontairement pas
couvert, dans `AndroidMoCap_unit_tests_FR.md`.

## 9. Build et distribution

Signature release lue depuis des variables d'environnement (jamais commitées), workflow GitHub
Actions (`.github/workflows/release.yml`) déclenché par un tag `vX.Y.Z` : téléchargement des deux
modèles MediaPipe, build, signature, publication d'une Release GitHub avec l'APK en pièce jointe.
Pas de Play Store. `isMinifyEnabled = true` en configuration release (R8 activé) :
shrinking + renommage actifs, `-dontoptimize` conservé délibérément (voir `proguard-rules.pro`) --
l'optimiseur R8 perturbe la détection d'appelant de Guava Flogger (dépendance transitive de
MediaPipe), source d'un crash au lancement sans cette option. Sans variables d'environnement de
signature release, `assembleRelease` retombe sur la signature debug -- seulement pour permettre de
tester un build release minifié en local (`adb install`), le workflow de publication a toujours les
vraies variables.

L'APK n'embarque que les bibliothèques natives des téléphones ARM (`abiFilters`). Celles de
MediaPipe pour x86, utiles aux seuls émulateurs, en faisaient presque la moitié.

Second workflow (`.github/workflows/ci.yml`) déclenché sur chaque pull request et chaque push sur
`main` : build debug (non signé, aucun secret nécessaire) + tests unitaires + lint, pour donner un
signal objectif avant toute décision de merge -- notamment sur les PR Dependabot. Un troisième
(`codeql.yml`) lance une analyse de sécurité statique sur les mêmes événements, et une fois par
semaine.

Vérification de mise à jour semi-automatique : au lancement, une fois toutes les 24 heures au plus
(un échec est retenté au lancement suivant), `network/UpdateChecker.kt` demande à l'API GitHub la
dernière Release (prereleases exclues). Si elle est plus récente que la version installée, une icône
du HUD ouvre sa page ; l'app ne télécharge ni n'installe rien d'elle-même.

Licence : PolyForm Shield 1.0.0 (voir `../LICENSE`), CLA en place pour les contributions externes
(`CLA_FR.md`, `CONTRIBUTING_FR.md`).

## 10. Dette technique et limites connues

Les limitations connues sont documentées directement dans la section concernée plutôt que dans une
liste séparée : palier `COMPATIBLE` en dessous de son débit cible (§3), comportement non défini sur
grand écran/tablette (§6), un œil lu plus fermé que l'autre téléphone à l'horizontale (§6),
inclinaison et pivotement du téléphone non compensés (§6), détection des clins d'œil, des joues et
de la langue apprise sur un seul visage (§7), calibration de la langue tirée à refaire si le
téléphone bouge (§7), traductions FR/EN pas encore validées par un locuteur natif (§11).

## 11. Localisation

Texte utilisateur externalisé en ressources : `res/values/strings.xml` contient l'anglais et sert de
repli par défaut (toute langue système sans dossier dédié, y compris ni français ni anglais, retombe
sur l'anglais) ; `res/values-fr/strings.xml` contient le français, utilisé explicitement quand la
langue système (ou le choix fait via le sélecteur par app) est le français. `android:localeConfig`
déclaré dans `AndroidManifest.xml` (`res/xml/locales_config.xml`, ordre en/fr) pour le sélecteur de
langue par app natif du système (réglages système, Android 13+ seulement). Sur les versions
antérieures, un sélecteur en-app couvre le même besoin (`ComfortSettingsScreen`, section "Langue de
l'app") : `MainActivity` étend `AppCompatActivity` (thème `Theme.AppCompat.DayNight.NoActionBar`,
requis -- `android:Theme.Material.NoActionBar` seul empêcherait
`AppCompatDelegate.setApplicationLocales()` de fonctionner sous Compose), et le manifeste déclare
`AppLocalesMetadataHolderService` (`autoStoreLocales="true"`) pour que le choix persiste
automatiquement d'un lancement à l'autre sur toutes les versions (stockage propre à AppCompat sous
API 33, délégué au `LocaleManager` plateforme au-delà) -- sans DataStore ni code de persistance
propre à ce projet. Changer la langue recrée l'Activity (comportement AppCompat documenté) : un
écran de réglages ouvert au moment du changement se ferme et revient à l'écran principal, cosmétique
mineur plutôt qu'un bug. `MainViewModel.rebindTrackingPipeline()` relie la source caméra et ses
compagnons pilotés par le cycle de vie au nouveau `LifecycleOwner` de l'Activity quand ça arrive (le
ViewModel, lui, survit à la recréation) -- sans ça, l'aperçu/l'overlay de mesh gelait pour de bon
(voir revue technique, point 63). Les 52 noms de blendshapes ARKit (`jawOpen`, `mouthSmileLeft`...) et les
identifiants techniques de protocole (`ConnectionType.IFACIALMOCAP`...) ne sont volontairement pas
traduits -- vocabulaire de protocole, pas texte d'affichage. Les messages d'erreur émis hors
`@Composable` (`MainViewModel`, `CameraController`, `FaceLandmarkerHelper`) sont résolus via
`Context.getString()`, chacune de ces classes ayant déjà accès à un `Context`/`Application`.
Traductions FR/EN pas encore validées par un locuteur natif.
