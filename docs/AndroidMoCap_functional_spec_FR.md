# AndroidMoCap — Spécification fonctionnelle

*🇬🇧 English version: [AndroidMoCap_functional_spec.md](AndroidMoCap_functional_spec.md)*

*Document de référence sur l'état courant du périmètre fonctionnel. Décrit ce que l'app fait
aujourd'hui, pour un lecteur non technique -- pas un journal, pas d'historique de décisions, pas de
feuille de route. Pour l'architecture et les choix d'implémentation, voir
`AndroidMoCap_technical_spec_FR.md`.*

## 1. Présentation générale

AndroidMoCap transforme un téléphone Android en tracker de capture de mouvement facial pour
VTubing : la caméra frontale capture le visage, l'app calcule un jeu de blendshapes (coefficients
d'expression faciale) et les transmet en direct, sur le réseau local, à un logiciel receveur sur PC
qui anime un avatar.

**Public visé** : streamers/VTubers utilisant un téléphone Android comme solution de tracking
facial, en alternative aux solutions iOS (iFacialMocap, FaceMotion3D) qui bénéficient d'un capteur
de profondeur dédié (TrueDepth) absent des téléphones Android.

**Ce que l'app n'est pas** : ni un afficheur d'avatar (contrairement à VTube Studio Android), ni un
service cloud (tout le traitement se fait sur l'appareil, et les données de suivi ne partent que
vers le PC choisi, sur le réseau Wi-Fi local), ni une app store-first (distribution actuelle
uniquement via GitHub Releases).

## 2. Cas d'usage principal

Un streamer installe l'app sur un téléphone Android, le positionne face à lui (main, support, pied
de table...), lance l'app, calibre une pose neutre, choisit le protocole et la cible réseau
correspondant à son logiciel VTuber, puis démarre son stream. Le téléphone tourne en continu
pendant toute la session, généralement sans qu'on y touche ni qu'on le regarde directement -- c'est
l'avatar affiché côté PC qui sert de retour visuel.

## 3. Périmètre fonctionnel

### 3.1 Capture et tracking

- Sélection automatique du meilleur pipeline disponible selon l'appareil, entre deux paliers :
  `STANDARD` pour les appareils haut de gamme (MediaPipe sur GPU, 30 images par seconde) et
  `COMPATIBLE` pour tous les autres (sur processeur, 20 images par seconde visées -- 15 en pratique
  avec une caméra régulière à 30). Le choix se base sur la classe de performance officielle Android
  ou, si l'appareil n'en déclare pas, sur le nombre de cœurs CPU et la RAM totale -- aucune
  configuration manuelle requise. Repli automatique du délégué GPU vers CPU si l'initialisation GPU
  échoue.
- Calcul de 52 blendshapes au format ARKit à partir de la caméra frontale (MediaPipe Face
  Landmarker). Deux blendshapes (`tongueOut`, `cheekPuff`) ne sont pas restitués de façon fiable par
  ce modèle -- limitation du modèle lui-même, pas un bug de l'app. Deux détections expérimentales,
  désactivées par défaut, y remédient (voir ci-dessous).
- **Détection expérimentale des clins d'œil, des joues et de la langue** -- lit les yeux et le bas
  du visage directement dans l'image de la caméra, sur le téléphone, sans calibration. Elle remplace
  MediaPipe pour les clins d'œil et les clignements (tête tournée comprise), le regard (que lunettes
  et reflets décalent), les joues gonflées (`cheekPuff`) et la langue (`tongueOut`), et l'aide pour la moue, le sourire, la bouche de côté et
  la lèvre inférieure rentrée. Activable dans "Fonctionnalités expérimentales" (§3.4), avec un
  curseur de lissage des yeux à cinq crans. Rangée en "Expérimental" car elle n'a appris qu'un seul
  visage pour l'instant : sur un deuxième, clins d'œil, langue et regard ont tenu, les joues gonflées
  n'ont pas été reconnues. Points faibles connus : les deux yeux regardent toujours du même côté, donc
  loucher exprès ne se voit pas ; un téléphone posé nettement sous le visage, où la
  langue est moins vue et où un grand sourire peut fermer un œil.
- **Détection expérimentale de la langue tirée** (`tongueOut`), plus ancienne, inutilisée quand la
  précédente est active -- cascade dédiée (porte d'ouverture de bouche → classement de l'image de la
  bouche par un petit modèle appris lors d'une calibration personnelle), activable dans
  "Fonctionnalités expérimentales" (§3.4). La calibration enregistre trois poses : langue dehors,
  langue rentrée, puis bouche grande ouverte. Elle est à refaire dès que le téléphone a bougé, sans
  quoi la langue risque de ne plus être détectée ; les calibrations des versions précédentes sont
  ignorées. Une fois la calibration effectuée, la valeur est envoyée aux protocoles réseau (§3.3),
  pas seulement affichée localement -- rangée en "Expérimental" du fait d'un risque résiduel de faux
  positif isolé.
- Estimation de la direction du regard (par œil, pitch/yaw) reconstruite à partir des blendshapes
  directionnels (`eyeLookUp/Down/In/OutLeft/Right`), MediaPipe ne fournissant pas cette donnée
  nativement.
  La mise à zéro prend pour centre le regard droit devant.
- Estimation de la rotation de la tête à partir de la matrice de transformation faciale fournie par
  MediaPipe, téléphone en portrait ou en paysage. Si le téléphone tourne lui-même comme un volant
  après le calibrage, ce mouvement est annulé ; s'il bascule ou pivote, il faut recalibrer la pose
  neutre.
- Overlay optionnel (désactivé par défaut) du mesh de tracking complet (478 points) superposé à
  l'aperçu caméra, à but de diagnostic visuel.

### 3.2 Calibrage

Calibrage manuel de la pose neutre, déclenché à la demande depuis le bandeau principal, avec un
compte à rebours de 5 secondes avant capture -- laisse le temps à l'utilisateur de reprendre une
expression neutre face à la caméra. Le visage détendu est mesuré pendant les deux dernières secondes,
puis retiré des expressions envoyées : l'avatar est détendu quand l'utilisateur l'est, pareil des deux
côtés, même si un œil est naturellement moins ouvert.

**Détection d'anomalie de calibrage** : le bouton de calibrage se teinte en rouge si la pose de
tête semble avoir dérivé depuis le dernier calibrage (visage au repos mais pose qui ne revient pas
près de zéro, ou perte de détection du visage suivie d'une redétection) -- purement informatif,
aucune action automatique, se résout uniquement par un nouveau calibrage explicite.

### 3.3 Connectivité réseau

Trois protocoles de sortie, mutuellement exclusifs (un seul actif à la fois, choix dans les
réglages) :

- **VMC/OSC** -- destiné à Blender, Unity (pas VTube Studio, qui ne reçoit pas ce protocole en
  entrée). L'app envoie les données vers une IP de PC saisie manuellement dans les réglages,
  toujours sur le port 39539.
- **Protocole compatible iFacialMocap/UDP** -- destiné à VBridger. Affiché "UDP / VBridger" dans
  l'interface (le nom "iFacialMocap" reste en mention secondaire pour rester trouvable par qui
  cherche ce terme précis, mais l'app ne se connecte pas à cette application tierce, elle implémente
  seulement un protocole compatible). L'app écoute passivement ; c'est le logiciel PC qui vient se
  connecter, à partir de l'IP du téléphone affichée dans les réglages -- aucune saisie manuelle côté
  téléphone pour ce chemin.
- **API Plugin VTube Studio** -- intégration directe, en contournant VMC/OSC que VTube Studio ne
  reçoit pas. IP et port (8001 par défaut) saisis manuellement, tous deux retenus. Popup d'autorisation à
  accepter dans VTube Studio à la première connexion (jeton ensuite mémorisé, avec nouvelle demande
  automatique s'il est révoqué entre-temps, plus un bouton "Oublier le jeton" en secours). Par
  défaut, l'app envoie les 52 blendshapes ARKit bruts en paramètres personnalisés, à mapper une fois
  par l'utilisateur dans l'éditeur de paramètres de VTube Studio pour animer un modèle Live2D -- l'app
  ne peut pas le faire à sa place. Un réglage optionnel ("Envoyer les paramètres équivalents à
  VBridger") bascule à la place vers les paramètres par défaut de VTube Studio (`FaceAngleX`,
  `MouthSmile`, `EyeOpenLeft`...), calculés avec les mêmes formules que VBridger lui-même -- pour un
  modèle déjà riggé pour VBridger ou pour les paramètres par défaut de VTube Studio, ça permet à
  l'app de remplacer VBridger entièrement, sans rien remapper. Les deux modes sont exclusifs (jamais
  combinés), et un écran en lecture seule liste précisément les paramètres actuellement envoyés.

Le téléphone et le PC receveur doivent être sur le même réseau Wi-Fi local dans les trois cas.

Quand une connexion VMC ou VTube Studio qui marchait se coupe (logiciel receveur fermé, Wi-Fi
coupé), l'app se reconnecte toute seule : l'icône de connexion passe à l'ambre pendant qu'elle
retente toutes les 3 secondes, et un appui annule. Un PC qui rame ne fait pas rejouer à l'avatar des
mouvements en retard : l'app saute des images le temps que VTube Studio rattrape.

### 3.4 Interface utilisateur

- **Écran de chargement au démarrage** : bref écran (logo de l'app, message "Chargement", barre de
  progression indéterminée) affiché pendant l'initialisation du pipeline de tracking (choix du
  palier, chargement du modèle MediaPipe, préparation de la caméra). Au premier lancement après une
  installation ou une mise à jour, le modèle peut mettre plusieurs secondes à se charger (environ 4
  sur un ROG Phone II), le temps de compiler ses programmes pour le GPU ; ils sont ensuite gardés en
  cache, et les lancements suivants sont bien plus rapides (une demi-seconde environ sur le même
  téléphone).
- **Bandeau HUD minimal**, affiché en permanence sur l'aperçu caméra plein écran : indicateur de
  détection du visage, bouton connexion/déconnexion, bouton de calibrage (avec anneau de compte à
  rebours), accès aux réglages. Chaque icône pivote sur elle-même pour rester lisible quel que soit
  l'angle auquel le téléphone est tenu ou posé.
- **Écran de réglages**, organisé en menu à 6 catégories (chacune son propre écran, retour vers le
  menu par flèche standard ou bouton/geste retour système) : Affichage (overlay du mesh de tracking,
  mode miroir), Blendshapes affichés (l'écran de sélection des blendshapes, voir ci-dessous),
  Connexion (type + cible réseau, seul le sous-bloc du type choisi affiché), Confort (mode économie
  d'énergie, seuil d'alerte batterie, langue de l'app), Fonctionnalités expérimentales (interrupteur
  de détection des clins d'œil, des joues et de la langue + lissage des yeux ; quand elle est
  désactivée, interrupteur de détection de la langue tirée + accès à son écran de calibration dédié,
  voir ci-dessus), Avancé (diagnostics -- palier actif, délégué GPU/CPU, visage détecté, latence
  d'inférence, état de calibration -- et niveau de log / partage du fichier de logs, fusionnés en
  une seule catégorie puisque les deux servent surtout au dépannage).
- **Mode miroir** (catégorie Affichage, activé par défaut) : mirrore ensemble l'orientation de tête,
  le regard et tous les blendshapes gauche/droite, cohérent avec l'aperçu caméra toujours mirroré --
  tourner la tête à droite fait tourner l'avatar vers la droite de l'écran, comme se regarder dans
  un miroir. Désactivé, envoie l'anatomie réelle à la place (tourner la tête à droite fait tourner
  l'avatar vers sa propre droite).
- **Écran de sélection des blendshapes affichés** : catalogue complet des 52 blendshapes ARKit,
  groupés par catégorie (sourcils, yeux, joues, nez, mâchoire, bouche, langue), avec recherche, plus
  un bouton "Tout désélectionner". Affiche la valeur en direct de chaque blendshape coché sur
  l'écran principal. Icône d'avertissement discrète à côté des blendshapes connus pour être mal
  restitués par MediaPipe (`jawForward`, `jawLeft`, `jawRight`, `mouthDimpleLeft/Right`,
  `cheekPuff`, `tongueOut`) -- informatif, n'empêche pas la sélection ; les deux derniers la perdent
  quand la détection expérimentale des clins d'œil, des joues et de la langue est active. Non
  conservée d'une session à l'autre par défaut, mais persistance activable dans ce même écran.
  Chaque blendshape a aussi un curseur de poids (×0,5 à ×2, toujours mémorisé), appliqué à la valeur
  affichée et envoyée, qu'il soit coché ou non ; un bouton "Réinitialiser" les remet tous à ×1.
- **Navigation** : chaque écran superposé (réglages et ses 6 catégories, sélection des blendshapes)
  se ferme via une flèche retour standard, le bouton retour matériel, ou le geste de balayage
  système (predictive back, Android 13+) -- les trois déclenchent la même action.
- **Langue** : français si le système est en français, anglais sinon. Deux façons de la changer :
  le sélecteur système par app (réglages Android, Android 13+ seulement), ou un sélecteur **dans
  l'app** (Confort > "Langue de l'app" -- "Suivre le système" / "Français" / "English"),
  qui fonctionne sur toutes les versions d'Android et mémorise le choix automatiquement d'un
  lancement à l'autre. Changer la langue depuis ce sélecteur ferme l'écran de réglages en cours
  (retour à l'écran principal) le temps d'appliquer le changement. Les noms de blendshapes ARKit
  (`jawOpen`, `mouthSmileLeft`...) restent en anglais technique quelle que soit la langue choisie --
  ce sont des identifiants de protocole, pas du texte d'affichage.

### 3.5 Gestion de l'énergie

- **Mode économie d'énergie** : après un délai d'inactivité configurable (aucun toucher de
  l'écran), assombrit l'écran au minimum et masque l'aperçu caméra affiché -- le tracking et
  l'envoi réseau continuent normalement en arrière-plan. Sortie immédiate au moindre toucher.
  Pensé pour les sessions longues où le téléphone est posé loin de l'utilisateur.
- **Alerte batterie faible** : overlay visuel (icône pulsante) quand la batterie descend sous un
  seuil configurable et que le téléphone n'est pas en charge.
- **Throttling thermique dynamique** : le débit d'analyse cible est réduit de moitié si l'appareil
  chauffe en cours de session (icône discrète dans le bandeau HUD), et remonte automatiquement dès
  que la chauffe retombe -- aucune action requise de l'utilisateur.

### 3.6 Distribution

Distribution en dehors du Play Store, via GitHub Releases (APK signé, publié automatiquement à
chaque tag de version). Vérification de mise à jour semi-automatique : au lancement, une fois par
jour au plus sauf si le dernier essai a échoué, l'app compare sa version à la dernière Release
GitHub. S'il en existe une plus récente, une icône du bandeau HUD en ouvre la page -- pas
d'installation silencieuse. Les versions beta ne sont jamais signalées.

## 4. Contraintes fonctionnelles transverses

- **Vie privée / réseau** : aucune communication autre que le flux volontaire vers la cible choisie
  par l'utilisateur, sur le réseau local, et la vérification de mise à jour (§3.6), où GitHub voit
  l'adresse IP publique de l'utilisateur mais rien d'autre sur lui -- pas de télémétrie, pas d'autre
  service tiers. L'absence de télémétrie est garantie et pas seulement voulue : la dépendance
  MediaPipe embarque le transport de télémétrie de Google, dont l'app désenregistre le backend dans
  le manifeste, de sorte que rien ne puisse partir.
- **Matériel requis** : un appareil physique avec caméra frontale et processeur ARM (presque tous les
  téléphones) ; l'émulateur Android ne fournit pas de flux caméra exploitable pour le tracking.
- **Version Android minimale** : Android 11 (API 30). À partir d'**Android 17 (API 37)**, l'accès
  au réseau local est une permission d'exécution : l'app la demande au premier démarrage d'une
  connexion, et aucun protocole ne peut atteindre le PC tant qu'elle n'est pas accordée.
- **Licence** : usage libre du logiciel, y compris commercial, à l'exception de la construction
  d'un produit concurrent -- voir `../LICENSE`.

## 5. Glossaire rapide

- **Blendshape** : coefficient (0 à 1) représentant l'intensité d'une expression faciale
  élémentaire (sourire, clignement, ouverture de mâchoire...), au format standardisé ARKit (52
  coefficients).
- **VMC (Virtual Motion Capture)** : protocole réseau basé sur OSC, standard de facto pour
  transmettre des données de mocap à des logiciels VTuber (Blender, Unity, VSeeFace... -- pas VTube
  Studio, qui utilise sa propre API Plugin, voir §3.3).
- **Palier de tracking** : niveau de pipeline choisi automatiquement selon les capacités de
  l'appareil (`COMPATIBLE` < `STANDARD`), déterminant le délégué (CPU/GPU) et le débit cible.
- **Perfect Sync** : convention (issue de VSeeFace/VBridger) désignant un rig d'avatar capable
  d'exploiter l'intégralité des 52 blendshapes ARKit, au-delà des expressions basiques.
