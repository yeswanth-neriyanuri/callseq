/** Stands in for the real one, so that the tests need no data module. */
package org.springframework.data.repository;
public interface CrudRepository<T, ID> extends Repository<T, ID> { <S extends T> S save(S entity); }
