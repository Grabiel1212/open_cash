@echo off

title OpenCash

cd /d "C:\Users\Administrador\Documents\CARPETA_DE_JUAN_NO_BORRAR\open_cash\v12\open_cash"

start "" javaw ^
--module-path "C:\javafx-sdk-21.0.9\lib" ^
--add-modules javafx.controls,javafx.fxml,javafx.media ^
-jar "target\utilsac-1.0-SNAPSHOT.jar"

exit