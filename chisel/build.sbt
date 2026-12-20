name := "xxcore-chisel"
version := "0.2.0"
scalaVersion := "2.13.18"

val chiselVersion = "7.13.0"

libraryDependencies ++= Seq(
  "org.chipsalliance" %% "chisel" % chiselVersion,
  "org.scalatest" %% "scalatest" % "3.2.19" % Test
)
addCompilerPlugin("org.chipsalliance" % "chisel-plugin" % chiselVersion cross CrossVersion.full)

Compile / mainClass := Some("xxcore.top.GenXxCore")
scalacOptions ++= Seq("-deprecation", "-feature", "-Xcheckinit", "-language:reflectiveCalls")
fork := true
