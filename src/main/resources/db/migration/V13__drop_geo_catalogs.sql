-- V13: Eliminar tablas locales de catálogos geográficos (países, estados, municipios, colonias)
-- Ahora estos catálogos se consumen dinámicamente desde APIs externas (CountriesNow + Zippopotam.us)
-- Se mantiene cat_ocupaciones como catálogo local de negocio.

DROP TABLE IF EXISTS cat_colonias CASCADE;
DROP TABLE IF EXISTS cat_municipios CASCADE;
DROP TABLE IF EXISTS cat_estados CASCADE;
DROP TABLE IF EXISTS cat_paises CASCADE;
