# Politique de confidentialité — GPS Perso

Dernière mise à jour : 11 décembre 2026

GPS Perso (`fr.maxence.gpsperso`) est une application de navigation à usage personnel, sans publicité et sans compte utilisateur. Le développeur ne collecte, ne stocke et ne revend aucune donnée personnelle : il n'existe aucun serveur propre à l'application.

## Données utilisées sur l'appareil

- **Position (GPS)** : utilisée pour afficher la carte, calculer l'itinéraire, guider, annoncer les radars, les limitations de vitesse et les incidents. La position est utilisée pendant que l'application est ouverte ou pendant un guidage actif (service de premier plan avec notification visible).
- **Agenda (facultatif)** : lu uniquement sur l'appareil pour proposer l'adresse d'un prochain rendez-vous comme destination. Rien n'est envoyé.
- **Réglages, favoris, adresses récentes, clés API saisies** : enregistrés uniquement sur l'appareil.

## Services tiers interrogés

Pour fonctionner, l'application envoie des requêtes à des services publics ou choisis par l'utilisateur. Ces requêtes peuvent contenir des coordonnées (position, destination, itinéraire) ou un texte recherché, sans aucun identifiant personnel :

- Cartes : OpenFreeMap
- Itinéraires et limitations : Valhalla (FOSSGIS), OpenStreetMap / Overpass
- Recherche d'adresses : Photon (Komoot)
- Trafic et limitations (si une clé est saisie) : TomTom, HERE
- Incidents : Bison Futé (DATEX II)
- Météo : Open-Meteo
- Prix des carburants : data.economie.gouv.fr
- Radars : Lufop
- Lieux et voix (si une clé est saisie) : Google (Places, Text-to-Speech), ElevenLabs — seul le texte des annonces vocales est envoyé aux services de voix

Chaque service applique sa propre politique de confidentialité.

## Partage, publicité, suivi

Aucune publicité, aucun outil de statistiques ni de suivi, aucun partage de données avec des tiers en dehors des requêtes ci-dessus.

## Suppression

Désinstaller l'application supprime toutes ses données de l'appareil.

## Contact

Via la page du projet : https://github.com/maxencedevos83/gps-perso/issues
